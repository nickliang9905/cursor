package com.example.fixchain.router;

import com.example.fixchain.common.store.HopMappingStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

@Configuration
public class RouterConfig {

    @Bean
    public HopMappingStore routerHopMappingStore(StringRedisTemplate redis) {
        return new HopMappingStore(redis, "rt", Duration.ofDays(2));
    }
}
