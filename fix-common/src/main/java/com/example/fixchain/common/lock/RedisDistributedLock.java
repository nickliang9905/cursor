package com.example.fixchain.common.lock;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Collections;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * A lightweight Redis {@code SET NX PX} distributed lock. It serializes all mutations of a
 * single GOID so concurrent execution reports / amend / cancel requests cannot corrupt the
 * one authoritative order record, and so an amend's {@code OrigClOrdID} always points at the
 * currently accepted ClOrdID (no in-flight race).
 */
@Component
public class RedisDistributedLock {

    private static final String PREFIX = "lock:";
    private static final RedisScript<Long> UNLOCK = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private final StringRedisTemplate redis;

    public RedisDistributedLock(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** Acquire, run the action, and always release. Spins with a short backoff until acquired. */
    public <T> T runLocked(String key, Duration leaseTime, Duration maxWait, Supplier<T> action) {
        String lockKey = PREFIX + key;
        String token = UUID.randomUUID().toString();
        long deadline = System.currentTimeMillis() + maxWait.toMillis();
        boolean acquired = false;
        try {
            while (System.currentTimeMillis() < deadline) {
                Boolean ok = redis.opsForValue().setIfAbsent(lockKey, token, leaseTime);
                if (Boolean.TRUE.equals(ok)) {
                    acquired = true;
                    break;
                }
                sleep();
            }
            if (!acquired) {
                throw new IllegalStateException("Could not acquire lock for " + key + " within " + maxWait);
            }
            return action.get();
        } finally {
            if (acquired) {
                redis.execute(UNLOCK, Collections.singletonList(lockKey), token);
            }
        }
    }

    private static void sleep() {
        try {
            Thread.sleep(20L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for lock", e);
        }
    }
}
