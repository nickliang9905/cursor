package com.ctpt.risk.business.smartorder;

import com.ctpt.risk.trading.bo.Order;

import java.math.BigDecimal;

/**
 * A node in the linked price-level traces maintained by {@link LongGrid}.
 */
class LGNode {

    // price level
    BigDecimal priceLevel;

    Order order;

    LGNode next;

    boolean hasHangingOrder() {
        return order != null && order.untradeQty() > 0;
    }

    LGNode link(BigDecimal key) {
        LGNode x = new LGNode();
        x.priceLevel = key;
        this.next = x;
        return x;
    }
}
