package com.example.fixchain.common.model;

/**
 * Lifecycle states of an order, mirrored on the FIX {@code OrdStatus(39)} values.
 * The state machine is the guard that prevents a late/stale execution report from
 * overwriting a newer state of the single authoritative order record.
 */
public enum OrderState {

    PENDING_NEW,
    NEW,
    PARTIALLY_FILLED,
    FILLED,
    PENDING_REPLACE,
    PENDING_CANCEL,
    REPLACED,
    CANCELED,
    REJECTED,
    EXPIRED,
    DONE_FOR_DAY;

    /** Terminal states can no longer be amended or cancelled. */
    public boolean isTerminal() {
        return this == FILLED
                || this == CANCELED
                || this == REJECTED
                || this == EXPIRED
                || this == DONE_FOR_DAY;
    }

    /** A request (new/replace/cancel) is in flight and not yet acknowledged. */
    public boolean isPending() {
        return this == PENDING_NEW || this == PENDING_REPLACE || this == PENDING_CANCEL;
    }

    /** The order is live on the venue and can be amended or cancelled. */
    public boolean isActive() {
        return this == NEW || this == PARTIALLY_FILLED || this == REPLACED;
    }
}
