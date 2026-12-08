package com.shortchain.config;

import org.springframework.stereotype.Component;

/**
 * 布隆过滤器就绪开关。
 *
 * 解决什么问题：布隆预热需要从 DB 全量加载短码，这段时间位图是「残缺」的。
 * 如果此时读链路照常查布隆，那些还没加载进来的有效短码会被判成「一定不存在」，
 * 直接返回 404 —— 而且布隆的假阴性不会自愈。
 *
 * 所以预热期间必须跳过布隆判断：宁可暂时失去穿透防护（无效短码会打到 DB），
 * 也不能误杀有效链接。
 */
@Component
public class BloomGate {


    private volatile boolean ready = false;

    /**
     * 预热是否已完成。
     * <p>
     * 读链路每次跳转都会调用，必须是纯内存读，不能有任何 IO。
     *
     * @return 预热完成返回 true（布隆可用）；未完成返回 false（跳过布隆）
     */
    public boolean isReady() {
        return this.ready;
    }

    /**
     * 标记预热完成，由启动器在全量加载成功后调用。
     * <p>
     * 只在两个地方调用：预热成功结束时，或预热被显式关闭时。
     * 预热失败时【不要】调用 —— 半灌的位图开闸比不开闸更危险。
     */
    public void markReady() {
        this.ready = true;
    }
}
