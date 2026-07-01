package com.example.fixchain.common.store;

import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

/**
 * Per-hop, per-service mapping between the session-scoped {@code ClOrdID} values and the
 * global GOID. Each service owns its OWN namespace (e.g. "gw", "rt") because every hop
 * rewrites {@code ClOrdID(11)} / {@code OrigClOrdID(41)} with its own values - they must
 * never be copied verbatim across sessions.
 *
 * <p>Three things are tracked per hop:</p>
 * <ul>
 *   <li>{@code down -> goid}: resolve the GOID from a ClOrdID we sent downstream.</li>
 *   <li>{@code down -> up}: rewrite an inbound execution report's ClOrdID back to the value
 *       the upstream party used, so the report can be routed one hop up.</li>
 *   <li>{@code goid -> currentDown}: the accepted downstream ClOrdID, used as
 *       {@code OrigClOrdID} when building the next amend/cancel.</li>
 * </ul>
 */
public class HopMappingStore {

    private final StringRedisTemplate redis;
    private final String ns;
    private final Duration ttl;

    public HopMappingStore(StringRedisTemplate redis, String namespace, Duration ttl) {
        this.redis = redis;
        this.ns = namespace;
        this.ttl = ttl;
    }

    private String k(String kind, String id) {
        return ns + ":" + kind + ":" + id;
    }

    public void mapDownToGoid(String downClOrdId, String goid) {
        redis.opsForValue().set(k("d2g", downClOrdId), goid, ttl);
    }

    public String goidOfDown(String downClOrdId) {
        return redis.opsForValue().get(k("d2g", downClOrdId));
    }

    public void mapDownToUp(String downClOrdId, String upClOrdId) {
        redis.opsForValue().set(k("d2u", downClOrdId), upClOrdId, ttl);
    }

    public String upOfDown(String downClOrdId) {
        return redis.opsForValue().get(k("d2u", downClOrdId));
    }

    public void setCurrentDown(String goid, String downClOrdId) {
        redis.opsForValue().set(k("cur", goid), downClOrdId, ttl);
    }

    public String currentDown(String goid) {
        return redis.opsForValue().get(k("cur", goid));
    }

    /** Resolve the GOID from an upstream (inbound request) ClOrdID. */
    public void mapUpToGoid(String upClOrdId, String goid) {
        redis.opsForValue().set(k("u2g", upClOrdId), goid, ttl);
    }

    public String goidOfUp(String upClOrdId) {
        return redis.opsForValue().get(k("u2g", upClOrdId));
    }

    /** Sequence used to mint unique per-hop downstream ClOrdIDs for a given GOID. */
    public long nextDownSeq(String goid) {
        Long v = redis.opsForValue().increment(k("seq", goid));
        return v == null ? 0L : v;
    }
}
