package com.ctpt.risk.business.smartorder;

import com.ctpt.risk.bean.qi.consts.OrderSide;
import com.ctpt.risk.business.smartorder.constant.SmartOrderState;
import com.ctpt.risk.business.smartorder.constant.SmartOrderType;
import com.ctpt.risk.error.ErrorCode;
import com.ctpt.risk.support.CommonUtil;
import com.ctpt.risk.trading.bo.Order;
import com.ctpt.risk.trading.exceptions.TradingException;
import com.ctpt.risk.trading.protocol.protocolclass.order.NewOrderSingle;
import com.ctpt.risk.trading.protocol.protocolclass.order.OrderReport;
import com.ctpt.risk.trading.protocol.protocolclass.order.basebo.QILoop;
import lombok.extern.slf4j.Slf4j;
import qit.protobuf.reference.common.TickSizeOuterClass;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.Map;

import static com.ctpt.risk.business.smartorder.SmartOrderConstants.F_BASE_PRICE;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.F_BUY_OFFSET;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.F_FROZEN_PRICE;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.F_FROZEN_SHARE;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.F_MAX_CYCLES;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.F_REMAIN;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.F_SELL_OFFSET;

/**
 * An automatically managed child order series sequentially triggered one by one.
 * <p>
 * Each child order has 0, 1, or 2 neighbors with opposite side.
 */
@Slf4j
public class Loop extends SmartOrder { // only support DAY

    // basePrice enums
    static final int BASE_TRADE_PRICE = 0;
    static final int BASE_LIMIT_PRICE = 1;
    static final int BASE_AVG_TRADE_PRICE = 2;

    // user-provided fields
    int basePrice;
    int buyOffset; // down shift ticks
    int sellOffset; // up shift ticks
    int maxCycles; // non-positive value for continually

    // inner runtime fields
    int remain; // non-positive value for continually
    BigDecimal frozenPrice; // valid only after PAUSE
    int frozenShare = 0; // non-zero only when paused (could be consumed only once)

    Loop(SmartOrderContext ctx) {
        super(ctx);
    }

    Loop(SmartOrderContext ctx, NewOrderSingle nos) {
        super(ctx, nos);
        QILoop loop = nos.getQiLoop();
        basePrice = loop.getBasePrice();
        buyOffset = loop.getBuyOffset();
        sellOffset = loop.getSellOffset();
        maxCycles = loop.getMaxCycles();
        this.remain = maxCycles << 1; // twice cycle
    }

    BigDecimal computeBasePrice(Order order) {
        switch (basePrice) {
            case BASE_TRADE_PRICE:
                return order.getLastTradePx();
            case BASE_LIMIT_PRICE:
                return order.getPrice();
            case BASE_AVG_TRADE_PRICE:
                String orderId = order.getClientOrderId();
                BigDecimal tta = order.getTotalTradeAmount();
                if (tta == null || tta.compareTo(BigDecimal.ZERO) == 0) { // impossible
                    log.error("Total traded amount is null or empty for orderId: {}", orderId);
                    return null;
                } else {
                    return tta.divide(BigDecimal.valueOf(order.getTotalTradeQuantity()), RoundingMode.HALF_UP);
                }
            default:
                return null;
        }
    }

    @Override
    void afterAnOrderFilled(Order order) {
        if (terminated()) {
            return;
        }
        if (remain <= 0) {
            terminate(SmartOrderState.DONE);
            return;
        }
        BigDecimal tradePrice = order.getLastTradePx();
        TickSizeOuterClass.TickSize tickSize = ctx.referenceService().locateTickSize(productId, tradePrice);
        if (tickSize == null) {
            errorMsg = "Tick not found for productId: " + productId;
            terminate(SmartOrderState.STOPPED);
            return;
        }
        BigDecimal bp = computeBasePrice(order);
        BigDecimal tickPrice = CommonUtil.toBigDecimal(tickSize.getTick());
        BigDecimal p;
        if (order.getSide() == OrderSide.BUY) {
            p = bp.add(tickPrice.multiply(BigDecimal.valueOf(sellOffset)));
        } else {
            p = bp.subtract(tickPrice.multiply(BigDecimal.valueOf(buyOffset)));
        }
        if (state == SmartOrderState.PAUSED) { // special case: FILLED during pausing
            // cache attributes of next order (and allow it to be directly placed when this loop is restored)
            frozenShare = quantity;
            frozenPrice = p;
        } else {
            placeOrder(p, quantity);
            remain--;
        }
    }

    @Override
    void beforeModify(NewOrderSingle modify) throws TradingException {
        if (totalTradedQty() > 0) {
            return;
        }
        QILoop loop = modify.getQiLoop();
        if (loop == null) {
            return;
        }
        if (loop.getBasePrice() != basePrice
                || loop.getBuyOffset() != buyOffset
                || loop.getSellOffset() != sellOffset) {
            throw new TradingException(ErrorCode.ORDER_MODIFY_QTY_ERROR, "Unable to modify basePrice, buyOffset, sellOffset");
        }
        int newMaxCycles = loop.getMaxCycles();
        if (newMaxCycles < maxCycles) {
            int consumed = (maxCycles << 1) - remain;
            if (consumed > newMaxCycles << 1) {
                throw new TradingException(ErrorCode.ORDER_MODIFY_QTY_ERROR, "Insufficient remain cycles");
            }
        }
    }

    @Override
    String setSpecialProperties(NewOrderSingle nos) {
        QILoop loop = nos.getQiLoop();
        if (loop == null) {
            return null;
        }
        basePrice = loop.getBasePrice();
        buyOffset = loop.getBuyOffset();
        sellOffset = loop.getSellOffset();
        int newMaxCycles = loop.getMaxCycles();
        remain = (newMaxCycles - maxCycles) * 2 + remain;
        maxCycles = newMaxCycles;
        return null;
    }

    @Override
    Map<String, Object> uniqueFields() {
        Map<String, Object> map = new HashMap<>();
        map.put(F_BASE_PRICE, basePrice);
        map.put(F_BUY_OFFSET, buyOffset);
        map.put(F_SELL_OFFSET, sellOffset);
        map.put(F_MAX_CYCLES, maxCycles);
        map.put(F_REMAIN, remain);
        map.put(F_FROZEN_PRICE, frozenPrice);
        map.put(F_FROZEN_SHARE, frozenShare);
        return map;
    }

    @Override
    boolean filled() {
        return quantity * maxCycles << 1 == totalTradedQty();
    }

    @Override
    void retryOnLimiter(String childId) {
        tryPause();
    }

    /**
     * Place a head order for a new loop
     * or restore for a special case:
     * last order might be filled during pause operation.
     */
    @Override
    void doArrange() {
        placeOrder();
        remain--;
    }

    /**
     * Restore this loop with uncompleted order.
     */
    @Override
    protected void tryRestore() {
        int fs = frozenShare;
        if (fs == 0) {
            terminate(SmartOrderState.STOPPED);
            errorMsg = "Unable to restore this loop due to absence of frozen share";
        } else {
            frozenShare = 0; // clear frozen state
            placeOrder(frozenPrice, fs);
            remain--;
        }
    }

    @Override
    int getType() {
        return SmartOrderType.LOOP;
    }

    @Override
    void reportUnique(OrderReport report, NewOrderSingle nos) {
        QILoop loop = new QILoop();
        loop.setBasePrice(basePrice);
        loop.setBuyOffset(buyOffset);
        loop.setSellOffset(sellOffset);
        loop.setMaxCycles(maxCycles);
        nos.setQiLoop(loop);
    }

    @Override
    String generateSuffix() {
        return "#GR_" + ((maxCycles << 1) - remain);
    }

    @Override
    void completeInnerChildCancellation(Order order) {
        BigDecimal price = order.getPrice();
        if (price == null) {
            terminate(SmartOrderState.STOPPED);
            errorMsg = "Null price detected on cancelled order: " + order.getClientOrderId();
        } else {
            frozenPrice = price;
            frozenShare = order.getQuantity() - order.getTotalTradeQuantity();
            remain++; // backtrack count
        }
    }
}
