package com.example.fixchain.common.fix;

import com.example.fixchain.common.model.OrderState;
import quickfix.field.OrdStatus;

/** Maps FIX {@code OrdStatus(39)} values onto our {@link OrderState} state machine. */
public final class OrdStatusMapper {

    private OrdStatusMapper() {
    }

    public static OrderState fromOrdStatus(char ordStatus) {
        switch (ordStatus) {
            case OrdStatus.PENDING_NEW:
                return OrderState.PENDING_NEW;
            case OrdStatus.NEW:
                return OrderState.NEW;
            case OrdStatus.PARTIALLY_FILLED:
                return OrderState.PARTIALLY_FILLED;
            case OrdStatus.FILLED:
                return OrderState.FILLED;
            case OrdStatus.PENDING_REPLACE:
                return OrderState.PENDING_REPLACE;
            case OrdStatus.PENDING_CANCEL:
                return OrderState.PENDING_CANCEL;
            case OrdStatus.CANCELED:
                return OrderState.CANCELED;
            case OrdStatus.REJECTED:
                return OrderState.REJECTED;
            case OrdStatus.EXPIRED:
                return OrderState.EXPIRED;
            case OrdStatus.DONE_FOR_DAY:
                return OrderState.DONE_FOR_DAY;
            default:
                return OrderState.NEW;
        }
    }

    public static char toOrdStatus(OrderState state) {
        switch (state) {
            case PENDING_NEW:
                return OrdStatus.PENDING_NEW;
            case PARTIALLY_FILLED:
                return OrdStatus.PARTIALLY_FILLED;
            case FILLED:
                return OrdStatus.FILLED;
            case PENDING_REPLACE:
                return OrdStatus.PENDING_REPLACE;
            case PENDING_CANCEL:
                return OrdStatus.PENDING_CANCEL;
            case REPLACED:
            case NEW:
                return OrdStatus.NEW;
            case CANCELED:
                return OrdStatus.CANCELED;
            case REJECTED:
                return OrdStatus.REJECTED;
            case EXPIRED:
                return OrdStatus.EXPIRED;
            case DONE_FOR_DAY:
                return OrdStatus.DONE_FOR_DAY;
            default:
                return OrdStatus.NEW;
        }
    }
}
