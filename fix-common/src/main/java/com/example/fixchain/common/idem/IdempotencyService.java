package com.example.fixchain.common.idem;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Deduplication of inbound requests. FIX resends ({@code PossDupFlag=Y}) and client
 * double-clicks must never produce a second order or a second downstream request.
 *
 * <ul>
 *   <li>Entry point dedups new orders by {@code SenderCompID + ClOrdID}.</li>
 *   <li>Amend/cancel are deduped by the request's own {@code ClOrdID} (unique by spec).</li>
 * </ul>
 */
@Component
public class IdempotencyService {

    private static final String PREFIX = "idem:";

    private final StringRedisTemplate redis;

    public IdempotencyService(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * @return true if this key is seen for the first time (caller should process it);
     *         false if it was already processed (caller should skip / return prior result).
     */
    public boolean firstTime(String key, String value, Duration ttl) {
        return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(PREFIX + key, value, ttl));
    }

    public String previousResult(String key) {
        return redis.opsForValue().get(PREFIX + key);
    }
}
