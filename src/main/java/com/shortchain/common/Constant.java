package com.shortchain.common;

public class Constant {
    /** 长链最大长度 */
    public static final int MAX_URL_LENGTH = 2048;

    /** 短链缓存 key 前缀：short:code:{shortCode} -> 原始长链 */
    public static final String SHORT_CODE = "short:code:";

    /** 短链缓存过期时间（秒），防止 Redis 内存无限膨胀 */
    public static final long SHORT_CODE_TTL = 7 * 24 * 60 * 60L; // 7 天

    /**
     * 短链缓存 TTL 的随机抖动上限（秒）。
     * <p>
     * 如果一批 key 在同一秒写入、TTL 完全相同，它们会在同一秒集体过期，
     * 那一瞬间所有请求同时回源 —— 这就是缓存雪崩。
     * 加 0~3600 秒的随机偏移，把过期时刻摊平到一小时内。
     * <p>
     * 为什么是 1 小时：相对 7 天只有 0.6%，不影响「7 天」这个业务语义，
     * 但足以打散「同一批写入」的同步性。抖动越大，缓存命中率越低，不要贪多。
     */
    public static final long TTL_JITTER_SECONDS = 3600;

    /** 幂等 key（sm3 -> shortCode）的过期时间（秒） */
    public static final long SM3_CODE_TTL = 7 * 24 * 60 * 60L; // 7 天

    public static final long SM3_SETNX_TTL = 30;

    /**
     * 空值缓存（负缓存）的过期时间（秒）。
     * <p>
     * 为什么是 60 秒而不是更长：
     * 短码由雪花 ID 经 Base62 单射生成，一个短码要么从出生就存在，要么永远不存在，
     * 不存在「先查不到、后来才有」的情况——所以从正确性上讲，永久缓存也没问题。
     * <p>
     * 但内存上不行：攻击者用不同的随机短码刷接口，每个都会留下一条记录。
     * 60 秒是折中：足以挡住「同一个不存在的短码被反复打」，又不让脏数据长期堆积。
     */
    public static final long NULL_VALUE_TTL = 60;
}
