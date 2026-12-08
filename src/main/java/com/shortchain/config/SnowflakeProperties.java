package com.shortchain.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Data
@Validated
@ConfigurationProperties(prefix = "shortchain.snowflake")
public class SnowflakeProperties {

    /** 机器 ID，0-31（雪花里占 5 bit） */
    @Min(0)
    @Max(31)
    private long workerId;

    /** 数据中心 ID，0-31（同样 5 bit） */
    @Min(0)
    @Max(31)
    private long datacenterId;
}
