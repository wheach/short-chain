package com.shortchain.config;

import cn.hutool.core.lang.Snowflake;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Slf4j
@Configuration
@EnableConfigurationProperties(SnowflakeProperties.class)
public class SnowflakeConfig {
    @Bean
    public Snowflake snowflake(SnowflakeProperties props) {
        log.info("初始化 Snowflake: workerId={}, datacenterId={}",
                props.getWorkerId(), props.getDatacenterId());
        return new Snowflake(props.getWorkerId(), props.getDatacenterId());
    }
}
