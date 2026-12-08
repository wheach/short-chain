package com.shortchain.service;

import java.time.LocalDateTime;

public interface ShortUrlService {

    String getOriginalUrl(String shortCode);

    /**
     * 禁用短链（逻辑失效，不删数据）。
     * <p>
     * 实现要点：先 UPDATE status=1，成功后再 DEL 缓存 —— 顺序反了会被旧值回填。
     * 不删布隆里的短码（布隆不支持删除），读链路靠 status 校验兜底。
     *
     * @return true = 本次禁用成功；false = 短码不存在或已处于禁用状态
     */
    boolean disable(String shortCode);

    /**
     * 生成短链。
     * <p>
     * 只保留这一个签名、不加重载：全项目唯一的业务调用方是
     * {@code ShortUrlController}，它本来就要传 expireAt，
     * 多一个单参重载只是「为一个不存在的调用方做兼容」。
     *
     * @param expireAt 过期时间，null 表示永不过期
     */
    String generateShortCode(String originalUrl, LocalDateTime expireAt);

}
