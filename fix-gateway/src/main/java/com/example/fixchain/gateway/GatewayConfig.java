package com.example.fixchain.gateway;

import com.example.fixchain.common.store.HopMappingStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

@Configuration
public class GatewayConfig {

    @Bean
    public HopMappingStore gatewayHopMappingStore(StringRedisTemplate redis) {
        return new HopMappingStore(redis, "gw", Duration.ofDays(2));
    }
}
