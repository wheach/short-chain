package com.shortchain.dto;

import jakarta.validation.constraints.Future;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 生成短链请求 DTO（接口入参）
 * 只暴露必要字段，与 Entity 解耦
 */
@Data
public class CreateShortUrlRequest {

    @NotBlank(message = "originalUrl 不能为空")
    @Size(max = 2048, message = "链接长度不能超过 2048")
    private String originalUrl;

    /**
     * 有效期，不传（null）表示永不过期。
     * <p>
     * {@code @Future} 只拦「传了但已经过去」的时间；格式非法（如 2026-13-45）
     * 会在 JSON 反序列化阶段就抛 HttpMessageNotReadableException，走不到这个注解。
     */
    @Future(message = "过期时间必须晚于当前时间")
    private LocalDateTime expireAt;

}
