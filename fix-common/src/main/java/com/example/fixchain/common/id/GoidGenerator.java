package com.example.fixchain.common.id;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;

/**
 * Generates the Global Order ID (GOID) at the chain entry point. Uses a Redis {@code INCR}
 * counter so the id is monotonic and cluster-safe. The GOID is what anchors "one order =
 * one record" across every service and across the whole amend/cancel lifecycle.
 */
@Component
public class GoidGenerator {

    private static final String SEQ_KEY_PREFIX = "seq:goid:";
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final StringRedisTemplate redis;

    public GoidGenerator(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public String next() {
        String day = LocalDate.now().format(DAY);
        Long seq = redis.opsForValue().increment(SEQ_KEY_PREFIX + day);
        long value = seq == null ? 0L : seq;
        return "G" + day + "-" + value;
    }
}
