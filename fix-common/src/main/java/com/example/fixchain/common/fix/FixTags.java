package com.example.fixchain.common.fix;

/**
 * User-defined FIX tags (>= 5000 so they never clash with standard fields). The GOID is
 * carried in every business message so that it is transparently propagated through every
 * hop of the chain, independently of the per-hop ClOrdID rewriting.
 */
public final class FixTags {

    /** Global Order ID, propagated on NewOrderSingle / CancelReplace / Cancel / ExecReport. */
    public static final int GOID = 11000;

    private FixTags() {
    }
}
