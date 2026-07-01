package com.example.fixchain.common.store;

import com.example.fixchain.common.model.Order;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * The single source of truth for orders. There is exactly one JSON record per GOID under
 * {@code order:{goid}}. Every service reads/writes this same record rather than keeping a
 * private copy, which is how we guarantee "one order = one piece of data".
 *
 * <p>Mutations are expected to be performed inside a {@code RedisDistributedLock} on the GOID,
 * with {@link #saveWithVersionBump(Order)} providing the optimistic version counter.</p>
 */
@Component
public class RedisOrderStore {

    private static final String KEY_PREFIX = "order:";

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;

    public RedisOrderStore(StringRedisTemplate redis, ObjectMapper objectMapper) {
        this.redis = redis;
        this.objectMapper = objectMapper;
    }

    private static String key(String goid) {
        return KEY_PREFIX + goid;
    }

    public boolean exists(String goid) {
        return Boolean.TRUE.equals(redis.hasKey(key(goid)));
    }

    public Order get(String goid) {
        String json = redis.opsForValue().get(key(goid));
        if (json == null) {
            return null;
        }
        try {
            return objectMapper.readValue(json, Order.class);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot deserialize order " + goid, e);
        }
    }

    /**
     * Creates the record only if it does not exist yet (idempotent create). Returns false
     * when the order already exists, so a duplicate/replayed NewOrderSingle cannot create a
     * second copy of the same order.
     */
    public boolean createIfAbsent(Order order) {
        long now = System.currentTimeMillis();
        order.setCreatedAt(now);
        order.setUpdatedAt(now);
        return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key(order.getGoid()), toJson(order)));
    }

    public void saveWithVersionBump(Order order) {
        order.setVersion(order.getVersion() + 1);
        order.setUpdatedAt(System.currentTimeMillis());
        redis.opsForValue().set(key(order.getGoid()), toJson(order));
    }

    private String toJson(Order order) {
        try {
            return objectMapper.writeValueAsString(order);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot serialize order " + order.getGoid(), e);
        }
    }
}
