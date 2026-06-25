package com.ctpt.risk.business.smartorder;

/**
 * Shared constant pool for the smart-order subsystem.
 *
 * <p>These values used to live as {@code static final} fields inside
 * {@code SmartOrderService}. They are gathered here so that the now independent
 * smart-order classes and the orchestrating service can share them without one
 * depending on the other.
 */
final class SmartOrderConstants {

    private SmartOrderConstants() {
    }

    static final String SYSTEM_ORDER = "SYSTEM_ORDER";

    // persistence field keys
    static final String TRIGGER_PRICE = "triggerPrice";
    static final String STOP_PRICE = "stopPrice";
    static final String MOVE_TICK = "moveTick";
    static final String DISPLAY_QTY = "displayQty";
    static final String PRICE_STRATEGY = "priceStrategy";
    static final String VARIANCE = "variance";
    static final String OFFSET = "offset";
    static final String START = "start";
    static final String PARTITION_STYLE = "partitionStyle";
    static final String PARTITION_VALUE = "partitionValue";
    static final String TRADING_STYLE = "tradingStyle";
    static final String MOVE_PRICE_TICK = "movePriceTick";
    static final String EXPECTED_PRICE = "expectedPrice";
    static final String END = "end";
    static final String FIELD_TRIGGERED = "triggered";

    static final String F_BASE_PRICE = "basePrice";
    static final String F_BUY_OFFSET = "buyOffset";
    static final String F_SELL_OFFSET = "sellOffset";
    static final String F_MAX_CYCLES = "maxCycles";
    static final String F_REMAIN = "remain";
    static final String F_FROZEN_PRICE = "frozenPrice";
    static final String F_FROZEN_SHARE = "frozenShare";

    static final String F_STEP = "step";
    static final String F_PROFIT_RATIO = "profitRatio";
    static final String F_NET_POS = "netPos";
    static final String F_MAX_NET_POS = "maxNetPos";
    static final String F_BUY_PRICE_SHIFT = "buyPriceShift";
    static final String F_SELL_PRICE_SHIFT = "sellPriceShift";

    static final String F_GRID_TYPE = "gridType";
    static final String F_BUY_PRICE_STRATEGY = "buyPriceStrategy";
    static final String F_SELL_PRICE_STRATEGY = "sellPriceStrategy";
    static final String F_BUY_QTY = "buyQuantity";
    static final String F_SELL_QTY = "sellQuantity";
    static final String F_STEP_TYPE = "stepType";
    static final String F_UPWARD_STEP = "upwardStep";
    static final String F_DOWNWARD_STEP = "downwardStep";
    static final String F_CEILING = "ceiling";
    static final String F_FLOOR = "floor";
    static final String F_BASE_LINE = "baseLine";

    // user-facing messages
    static final String LOW_BUY_STOP_PRICE = "For buy-side orders,the limit price in the StopOrder must be greater than or equal to the trigger price in the StopOrder.";
    static final String HIGH_SELL_STOP_PRICE = "For sell-side orders,the limit price in StopOrder must be less than or equal to the trigger price in StopOrder.";
    static final String EXPIRE_MESSAGE = "The order has expired.";
    static final String SMART_ORDER_ABSENT = "no such smart order: ";
    static final String MODIFY_TRIGGER_PRICE = "The trigger price cannot be modified after it has been triggered.";
}
