package com.shortchain.service.impl;

import cn.hutool.core.lang.Snowflake;
import cn.hutool.crypto.SmUtil;
import com.alibaba.csp.sentinel.Entry;
import com.alibaba.csp.sentinel.EntryType;
import com.alibaba.csp.sentinel.SphU;
import com.alibaba.csp.sentinel.Tracer;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeException;
import com.alibaba.csp.sentinel.slots.block.flow.param.ParamFlowException;
import com.shortchain.common.ResultCode;
import com.shortchain.common.exception.BusinessException;
import com.shortchain.config.BloomGate;
import com.shortchain.entity.ShortUrl;
import com.shortchain.mapper.ShortUrlMapper;
import com.shortchain.service.ShortUrlService;
import com.shortchain.util.Base62Util;
import com.shortchain.util.RedissonBloomFilterUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.net.MalformedURLException;
import java.net.URL;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.shortchain.common.Constant.*;

/**
 * 短链服务实现类
 * 核心业务：URL 合法性校验 + 短码生成 + 跳转
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class ShortUrlServiceImpl implements ShortUrlService {

    private final RedissonBloomFilterUtil bloomFilter;

    private final ShortUrlMapper shortUrlMapper;

    private final StringRedisTemplate stringRedisTemplate;

    private final Snowflake snowflake;

    private final BloomGate bloomGate;

    private static final Pattern SHORT_CODE_PATTERN = Pattern.compile("[0-9a-zA-Z]{1,11}");

    @Override
    public String generateShortCode(String originalUrl,LocalDateTime expireAt) {
        try(Entry entry = SphU.entry("createShortUrl" , EntryType.OUT,1,originalUrl)) {
            // 1. 长度超限单独提示（40003），单独判断才能与"格式非法"区分
            if (originalUrl != null && originalUrl.length() > MAX_URL_LENGTH) {
                log.warn("[URL超长] length={}", originalUrl.length());
                throw new BusinessException(ResultCode.URL_TOO_LONG);
            }
            // 2. 合法性校验（40002）
            if (!isValidUrl(originalUrl)) {
                log.warn("[URL校验失败] originalUrl={}", originalUrl);
                throw new BusinessException(ResultCode.INVALID_URL);
            }
            // 2. 计算 originalUrl 的 SM3 哈希值，作为幂等唯一键
            String sm3Url = SmUtil.sm3(originalUrl);

            // 3. SETNX 抢占 注意：此时 shortCode 还没生成，先用占位符 "1" 抢占
            Boolean isSuccess = stringRedisTemplate.opsForValue()
                    .setIfAbsent(sm3Url, "1", SM3_SETNX_TTL, TimeUnit.SECONDS);

            String shortCode;
            if (!Boolean.TRUE.equals(isSuccess)) {
                // 3a. 抢占失败：说明该长链可能已有短链，从 Redis 查出已存在的 shortCode
                shortCode = stringRedisTemplate.opsForValue().get(sm3Url);
                // 注意：占位符是 "1"，只有拿到有效的短码才直接返回，否则回源 DB
                if (shortCode != null && !shortCode.isEmpty() && !"1".equals(shortCode)) {
                    // 幂等命中：Redis 里只存了短码、没有 status，必须回查一次 DB 才能判断是否被禁用。
                    // 为什么必须拦：uk_sm3_url 唯一索引决定了「一个长链只能有一个短码」，
                    // 禁用后无法再生成新短码，只能拒绝；否则用户会拿到一个「生成成功但打不开」的短码。
                    ShortUrl cached = shortUrlMapper.selectByShortCode(shortCode);
                    if (cached != null && Integer.valueOf(1).equals(cached.getStatus())) {
                        log.warn("[幂等命中-已禁用] sm3Url={}, shortCode={}", sm3Url, shortCode);
                        throw new BusinessException(ResultCode.LINK_DISABLED);
                    }
                    return shortCode;
                }
                // Redis 里是占位符或已过期：回源 DB 查询已存在的短码
                ShortUrl existEntity = shortUrlMapper.selectBySm3(sm3Url);
                if (existEntity != null) {
                    // 同上：已禁用的长链不允许再次生成
                    if (Integer.valueOf(1).equals(existEntity.getStatus())) {
                        log.warn("[幂等回源-已禁用] sm3Url={}, shortCode={}", sm3Url, existEntity.getShortCode());
                        throw new BusinessException(ResultCode.LINK_DISABLED);
                    }
                    shortCode = existEntity.getShortCode();
                    stringRedisTemplate.opsForValue().set(sm3Url, shortCode, SM3_CODE_TTL, TimeUnit.SECONDS);
                    return shortCode;
                }
                // 极端情况：抢占失败但 DB 也没有，降级为重新生成
                return doGenerate(originalUrl, sm3Url,expireAt);
            } else {
                // 3b. 抢占成功：生成新的短码
                return doGenerate(originalUrl, sm3Url,expireAt);
            }
        }catch (BlockException e){
            throw new BusinessException(ResultCode.RATE_LIMITED);  // 改这一行
        }
    }

    /**
     * 生成短码并落库、写缓存（抢占成功后的公共逻辑）
     */
    private String doGenerate(String originalUrl, String sm3Url,LocalDateTime expireAt) {
        long id = snowflake.nextId();
        log.info("workerId={}, dc={}", snowflake.getWorkerId(id), snowflake.getDataCenterId(id));
        String shortCode = Base62Util.encode(id);

        // 1. 先落库：DB 是事实源，唯一索引兜底
        ShortUrl entity = new ShortUrl();
        entity.setId(id);
        entity.setShortCode(shortCode);
        entity.setOriginalUrl(originalUrl);
        entity.setSm3Url(sm3Url);
        entity.setStatus(0);
        // 有效期：null = 永不过期。它是「业务事实」，不能只靠缓存 TTL 表达——
        // 缓存会因重启/淘汰/FLUSHDB 消失，回源后仍要能判断这条链接是否已过期。
        entity.setExpireAt(expireAt);
        entity.setCreatedAt(LocalDateTime.now());
        entity.setUpdatedAt(LocalDateTime.now());

        try {
            shortUrlMapper.insert(entity);
        } catch (DuplicateKeyException e) {
            // 并发下同一长链已被别的线程落库：回查并返回已有短码（幂等）
            ShortUrl exist = shortUrlMapper.selectBySm3(sm3Url);
            if (exist == null) {
                exist = shortUrlMapper.selectByShortCode(shortCode);
            }
            if (exist != null) {
                // 与幂等路径同源：已禁用的长链不允许再次生成，
                // 否则用户会拿到一个「生成成功但打不开」的短码。
                if (Integer.valueOf(1).equals(exist.getStatus())) {
                    log.warn("[并发幂等-已禁用] sm3Url={}, shortCode={}", sm3Url, exist.getShortCode());
                    throw new BusinessException(ResultCode.LINK_DISABLED);
                }
                // 顺手补一下幂等键，避免后续再次回源 DB
                stringRedisTemplate.opsForValue()
                        .set(sm3Url, exist.getShortCode(), SM3_CODE_TTL, TimeUnit.SECONDS);
                return exist.getShortCode();
            }
            // 理论不可达：冲突却查不到记录，继续抛出
            throw e;
        }

        // 2. 落库成功，再写 Redis（幂等键 + 跳转缓存预热）
        stringRedisTemplate.opsForValue().set(sm3Url, shortCode, SM3_CODE_TTL, TimeUnit.SECONDS);
        String key = SHORT_CODE + shortCode;
        // 生成时也要加抖动：批量生成（如活动导入）是「同一秒写入大量 key」的主场景，
        // 漏了这一处，抖动就只作用于「被访问过的 key」，等于没做。
        // TTL 必须走 ttlForExpire：有有效期时取 min(7天抖动, 剩余秒数)，
        // 让缓存恰好在 expireAt 时刻自然消失，不依赖定时任务扫库。
        stringRedisTemplate.opsForValue().set(key, entity.getOriginalUrl(), ttlForExpire(expireAt), TimeUnit.SECONDS);

        // 3. 最后加布隆（DB 有记录才加)
        bloomFilter.add(shortCode);
        return shortCode;
    }

    @Override
    public String getOriginalUrl(String shortCode) {
        Entry entry = null;
        try {
            entry = SphU.entry("redirect", EntryType.OUT, 1, shortCode);
            // 1. 先判断 shortCode 是否为空（安全性）
            if (shortCode == null || shortCode.isEmpty()) {
                return null;
            }

            // 2. 短码格式校验：必须在布隆之前——布隆要走一次 Redis 往返，
            //    能在本地拦掉的请求不该花这次网络开销。
            //    注意这只是「廉价过滤」，挡的是超长串、非法字符；
            //    格式合法的随机短码它一个都挡不住，真正的拦截靠布隆。
            Matcher url = SHORT_CODE_PATTERN.matcher(shortCode);
            if (!url.matches()){
                return null;
            }

            if(bloomGate.isReady() && !bloomFilter.mightContain(shortCode)){
                //如果布隆过滤器中不存在，则必然不存在
                return null;
            }
            // 2. 拼接缓存 key，查 Redis
            String key = SHORT_CODE + shortCode;
            // 说明：这里没有用 getAndExpire（底层 GETEX）把「读 + 续期」合并成一次往返，
            // 因为空值缓存复用了同一个 key：GETEX 会【无条件】重置 TTL，
            // 一旦命中空串，60 秒会被续成 7 天，正好毁掉负缓存「不堆积脏数据」的性质。
            // 想省这一次往返，得先把负缓存拆到独立 key（如 short:miss:{code}）。
            String originalUrl = stringRedisTemplate.opsForValue().get(key);
            if (originalUrl != null) {
                // 2a. 命中空值缓存：确定不存在，直接返回。
                //     注意这里【不能】续期，否则 60 秒会被续成 7 天，脏数据堆积。
                if (originalUrl.isEmpty()) {
                    return null;
                }
                // 2b. 正常命中：直接返回，【不续期】。
                //   为什么删掉滑动续期：续期只能无条件续 7 天，而缓存值只有 URL，
                //   算不出「距离 expireAt 还剩多少秒」，会把已过期链接的 TTL 拉回 7 天，
                //   有效期功能被缓存整个绕过。代价是热点 key 每 7 天回源一次主键查询。
                //   注意：续期防的是「击穿」，不是「雪崩」；雪崩靠 TTL 抖动（写入时定死），
                //   删掉续期后抖动反而不再被洗掉。详见 docs/缓存防护优化方案.md 附录 C 决策 2
                return originalUrl;
            }

            // 3. Redis 未命中，回源 MySQL
            ShortUrl entity = shortUrlMapper.selectByShortCode(shortCode);
            if (entity == null) {
                // 3a. 写负缓存：同一个 key，值为空串，60 秒后自动消失
                stringRedisTemplate.opsForValue().set(key, "", NULL_VALUE_TTL, TimeUnit.SECONDS);
                // 验证期用 info；压测或上线前降到 debug，否则攻击流量会把日志刷爆
                log.info("[负缓存写入] shortCode={}, ttl={}s", shortCode, NULL_VALUE_TTL);
                return null;
            }

            // status 禁用校验（读侧兜底）：
            // 用 Integer.valueOf(1).equals(...) 而不是 == 1 —— status 是 Integer，
            // == 会触发自动拆箱，DB 里一旦是 NULL 就 NPE。
            // 这里也写负缓存：禁用后缓存已被 DEL，高频的违规链接会反复打 DB，60 秒负缓存能挡住。
            if(Integer.valueOf(1).equals(entity.getStatus())){
                stringRedisTemplate.opsForValue().set(key, "", NULL_VALUE_TTL, TimeUnit.SECONDS);
                log.warn("[已禁用] shortCode={}", shortCode);
                return null;
            }

            // 有效期校验（读侧兜底）：expireAt = null 表示永不过期。
            // 缓存 TTL 已经对齐 expireAt（ttlForExpire），正常情况这里不会命中；
            // 但只要缓存因重启/淘汰/FDB 丢失过，回源就会走到这里——这是唯一可靠的过期判断。
            // 同样写 60 秒负缓存：已过期链接被高频访问时不必反复打 DB。
            if (entity.getExpireAt() != null && entity.getExpireAt().isBefore(LocalDateTime.now())) {
                stringRedisTemplate.opsForValue().set(key, "", NULL_VALUE_TTL, TimeUnit.SECONDS);
                log.warn("[已过期] shortCode={}, expireAt={}", shortCode, entity.getExpireAt());
                return null;
            }

            // 4. 回填缓存，TTL 与有效期对齐（无有效期时走 7 天 + 抖动）
            stringRedisTemplate.opsForValue().set(key, entity.getOriginalUrl(),
                    ttlForExpire(entity.getExpireAt()), TimeUnit.SECONDS);
            return entity.getOriginalUrl();
        } catch (BlockException e) {
            // 按 BlockException 的具体子类区分拦截原因
            if (e instanceof DegradeException) {
                throw new BusinessException(ResultCode.SERVICE_DEGRADED);   // 熔断
            } else if (e instanceof ParamFlowException) {
                throw new BusinessException(ResultCode.HOT_PARAM_LIMITED);  // 热点参数限流
            } else {
                throw new BusinessException(ResultCode.RATE_LIMITED);       // 整体限流（FlowException 等）
            }
        } catch (Exception t) {
            // 只上报业务异常（Exception），不放 Error（OOM 等）进来，避免污染熔断统计
            Tracer.trace(t);
            throw t;
        } finally {
            if (entry != null) {
                entry.exit();
            }
        }
    }


    /**
     * 禁用短链：Cache Aside 标准顺序——先更新 DB，成功后再失效缓存。
     * <p>
     * 顺序不能反：先删缓存再改 DB，并发下会有请求在两步之间回源读到旧 status=0，
     * 把旧值回填进缓存，等于白删。
     * <p>
     * 不删布隆里的短码（布隆不支持删除）：链路是「布隆说有 → 缓存已删 → 回源 → 校验 status → 404」，通的。
     */
    @Override
    public boolean disable(String shortCode) {
        if(shortCode == null){
            return false;
        }
        int rows = shortUrlMapper.updateStatusToDisabled(shortCode);
        if(rows == 0 ){
            return false;
        }
        try {
            stringRedisTemplate.delete(SHORT_CODE + shortCode);
        } catch (Exception e) {
            // DB 已经改成 status=1 了，缓存却没删掉：这条短链在缓存过期前仍然能访问。
            // 日志里必须带上 key，运维才能手动 DEL 清理。
            log.error("[禁用] DB 已置 status=1，但缓存删除失败，需人工 DEL key={}",
                    SHORT_CODE + shortCode, e);
            // 包装成业务异常：GlobalExceptionHandler 只处理 BusinessException，
            // 直接 throw e 会走 Spring 默认 /error，返回结构不是项目的统一 Result。
            // 不能吞掉异常返回 true —— 那是「以为禁用了，实际链接还活着」。
            throw new BusinessException(ResultCode.SERVICE_DEGRADED);
        }
        return true;
    }




    private long nextShortCodeTtl() {
        return SHORT_CODE_TTL+ ThreadLocalRandom.current().nextInt((int) TTL_JITTER_SECONDS);
    }

    /**
     * 计算缓存 TTL：与业务有效期对齐。
     * <p>
     * 三个设置点共用这一个方法（生成预热、回源回填、负缓存除外），
     * 避免「改了这处漏了那处」——TTL 有三处设置点，漏一个就前功尽弃。
     *
     * @param expireAt 业务过期时间，null 表示永不过期
     * @return TTL 秒数，恒 &gt;= 1
     */
    private long ttlForExpire(LocalDateTime expireAt) {
        if (expireAt == null) {
            // 永不过期：走 7 天 + 抖动，抖动负责摊开「同批写入的 key」
            return nextShortCodeTtl();
        }
        long remain = Duration.between(LocalDateTime.now(), expireAt).getSeconds();
        if (remain <= 0) {
            // expireAt 恰好在计算瞬间过去（或不足 1 秒，getSeconds 截断成 0）。
            // 返回 1 秒而不是 0：Redis 收到 <=0 的 TTL 会直接删 key，
            // 语义上「写一个 1 秒后消失的缓存」比「写一个立刻被删的缓存」更清楚，
            // 也不依赖驱动对 0 的处理方式。
            return 1;
        }
        // 取 min：30 天后过期的链接不该在缓存里待 30 天（浪费内存），
        // 1 小时后过期的链接必须在 1 小时后失效（正确性）。
        return Math.min(nextShortCodeTtl(), remain);
    }

    private boolean isValidUrl(String url) {
        // 1. 非空校验
        if (url == null || url.isBlank()) {
            return false;
        }
        // 2. 长度校验
        if (url.length() > MAX_URL_LENGTH) {
            return false;
        }
        try {
            // 3. 用 URL 解析，格式错误会抛 MalformedURLException
            URL parsed = new URL(url);
            // 4. 协议白名单：只允许 http / https
            String protocol = parsed.getProtocol();
            if (!"http".equalsIgnoreCase(protocol) && !"https".equalsIgnoreCase(protocol)) {
                return false;
            }
            // 5. 必须有合法的 host
            return parsed.getHost() != null && !parsed.getHost().isBlank();
        } catch (MalformedURLException e) {
            // 解析失败，说明格式不合法
            return false;
        }
    }
}
