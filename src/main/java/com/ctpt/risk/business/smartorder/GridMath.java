package com.ctpt.risk.business.smartorder;

import java.math.BigDecimal;

/**
 * Pure arithmetic helpers shared by the grid family of smart orders.
 *
 * <p>These methods carry no state and were previously {@code static} members of
 * {@code SmartOrderService}; they are gathered here so the grid order classes can
 * stay independent of the service.
 */
final class GridMath {

    private GridMath() {
    }

    static BigDecimal trim2greater(BigDecimal fence, BigDecimal x) {
        return fence == null || fence.compareTo(x) <= 0 ? x : fence;
    }

    static BigDecimal trim2smaller(BigDecimal fence, BigDecimal x) {
        return fence == null || fence.compareTo(x) >= 0 ? x : fence;
    }

    /**
     * Return a value lower than or equal to x.
     */
    static BigDecimal floor(BigDecimal x, BigDecimal base, BigDecimal step) {
        BigDecimal r = x.subtract(base).remainder(step);
        if (r.signum() < 0) {
            r = r.add(step);
        }
        return x.subtract(r);
    }

    /**
     * Return a value higher than or equal to x.
     */
    static BigDecimal ceiling(BigDecimal x, BigDecimal base, BigDecimal step) {
        BigDecimal r = x.subtract(base).remainder(step);
        if (r.signum() > 0) {
            r = r.subtract(step); // shift complement
        }
        return x.subtract(r); // move upward
    }

    /**
     * Return a value lower than x.
     */
    static BigDecimal lower(BigDecimal x, BigDecimal base, BigDecimal step) {
        BigDecimal r = x.subtract(base).remainder(step);
        if (r.signum() <= 0) {
            r = r.add(step);
        }
        return x.subtract(r); // move downward
    }

    /**
     * Return a value higher than x.
     */
    static BigDecimal higher(BigDecimal x, BigDecimal base, BigDecimal step) {
        BigDecimal r = x.subtract(base).remainder(step);
        if (r.signum() >= 0) {
            r = r.subtract(step);
        }
        return x.subtract(r);
    }
}
