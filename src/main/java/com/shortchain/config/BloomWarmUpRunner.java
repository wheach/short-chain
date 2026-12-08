package com.shortchain.config;

import com.shortchain.entity.ShortUrl;
import com.shortchain.mapper.ShortUrlMapper;
import com.shortchain.util.RedissonBloomFilterUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 布隆过滤器预热器。
 * <p>
 * 解决什么问题：布隆位图是「可丢」的数据 —— FLUSHDB、应用重启、Redis 崩溃后 RDB 丢数据，
 * 都会让位图里缺一批短码。而布隆的假阴性（说「不存在」，实际存在）不会自愈：
 * 代码在布隆返回 false 时直接 return，永远走不到「查 DB 回填」那一步。
 * 结果是这些短码【永久 404】，只有从 DB 重建才能修好。
 * <p>
 * 执行时机：ApplicationRunner，在容器刷新完成后、应用启动收尾阶段执行。
 * 注意它【不等于】「启动完成前不接流量」—— Tomcat 在更早的 finishRefresh() 阶段
 * 就已经开始 accept 连接了，所以预热期间一定有请求打进来，必须靠 BloomGate 兜住。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BloomWarmUpRunner implements ApplicationRunner {

    /** 单批从 DB 捞取的条数：太小往返多，太大会让单页结果集占内存 */
    private static final int BATCH_SIZE = 1000;

    private final ShortUrlMapper shortUrlMapper;

    private final RedissonBloomFilterUtil bloomFilter;

    private final BloomGate bloomGate;

    /**
     * 预热开关。只控制「启动时要不要从 DB 重建位图」，<b>不控制「布隆是否生效」</b>。
     * <p>
     * <b>true（默认）</b>：启动时从 DB 全量加载短码灌进布隆，加载完成后才开闸
     * （{@link BloomGate#markReady()}），加载期间读链路跳过布隆。<br>
     * <b>false</b>：跳过重建，直接开闸。读链路照常查布隆，用的是 Redis 里<b>当前那一份</b>位图。
     * 效果等价于本次改造之前的行为，用于「预热本身出问题」时的紧急回滚
     * （例如预热拖慢启动、Mapper 报错、或临时不想让启动依赖 DB）。
     * <p>
     */
    @Value("${shortchain.bloom.warm-up-enabled:true}")
    private boolean enabled;

    @Override
    public void run(ApplicationArguments args) {
        if (!enabled) {
            // 这里的 markReady 是「假定位图完整」，不是「关闭布隆」。
            // 位图若已被清空，开闸后会全站 404 —— 这是显式选择，日志必须把后果写出来。
            log.warn("[布隆预热] 已禁用，将直接使用 Redis 中现有位图；若位图已被清空，将导致有效短码 404");
            bloomGate.markReady();
            return;
        }

        long start = System.currentTimeMillis();
        long lastId = 0L;
        long loaded = 0L;

        // 数据量大时预热要几十秒，先打一行开始日志，避免运维以为启动卡死
        log.info("[布隆预热] 开始, batchSize={}", BATCH_SIZE);

        try {
            while (true) {
                List<ShortUrl> shortUrls = shortUrlMapper.selectBatchAfterId(lastId, BATCH_SIZE);
                if (shortUrls.isEmpty()) {
                    break;
                }
                for (ShortUrl shortUrl : shortUrls) {
                    bloomFilter.add(shortUrl.getShortCode());
                    lastId = shortUrl.getId();
                    loaded++;
                }
            }

            bloomGate.markReady();
            log.info("[布隆预热] 完成, loaded={}, bloomCount={}, cost={}ms",
                    loaded, bloomFilter.count(), System.currentTimeMillis() - start);
        } catch (Exception e) {
            log.error("[布隆预热] 失败, 已加载 {} 条, 布隆将停用", loaded, e);
        }
    }
}
