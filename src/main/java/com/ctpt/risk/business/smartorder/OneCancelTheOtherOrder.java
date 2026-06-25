package com.ctpt.risk.business.smartorder;

import com.ctpt.risk.bean.qi.Market;
import com.ctpt.risk.bean.qi.consts.OrderSide;
import com.ctpt.risk.business.smartorder.constant.SmartOrderState;
import com.ctpt.risk.business.smartorder.constant.SmartOrderType;
import com.ctpt.risk.error.ErrorCode;
import com.ctpt.risk.support.BusinessEx;
import com.ctpt.risk.support.UUIDUtil;
import com.ctpt.risk.trading.bo.Order;
import com.ctpt.risk.trading.exceptions.TradingException;
import com.ctpt.risk.trading.protocol.protocolclass.enums.OrderType;
import com.ctpt.risk.trading.protocol.protocolclass.order.NewOrderSingle;
import com.ctpt.risk.trading.protocol.protocolclass.order.OrderCancelReplaceRequest;
import com.ctpt.risk.trading.protocol.protocolclass.order.OrderReport;
import com.ctpt.risk.trading.protocol.protocolclass.order.basebo.QIOCO;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

import static com.ctpt.risk.business.smartorder.SmartOrderConstants.EXPECTED_PRICE;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.FIELD_TRIGGERED;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.HIGH_SELL_STOP_PRICE;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.LOW_BUY_STOP_PRICE;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.MODIFY_TRIGGER_PRICE;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.STOP_PRICE;

public class OneCancelTheOtherOrder extends MarketWatcher {

    // the expected order shares most fields with the protector, but they can differ from each other in
    // price type and price fields

    BigDecimal expectedPrice;
    BigDecimal stopPrice;

    OneCancelTheOtherOrder(SmartOrderContext ctx) {
        super(ctx);
    }

    OneCancelTheOtherOrder(SmartOrderContext ctx, NewOrderSingle nos) {
        super(ctx, nos);
        QIOCO oco = nos.getQiOCO();
        this.expectedPrice = oco.getExpectedPrice();
        this.stopPrice = nos.getTriggerPrice();
    }

    @Override
    synchronized void receive(Market market) {
        if (stopPriceReached(market, side == OrderSide.BUY, stopPrice)) {
            // cancel the expected order, OK to fail (filled)
            tryCancelChildren();
            triggered = true;
            persist();
        }
    }

    void checkBuy(BigDecimal lastTradePrice) throws BusinessEx {
        if (limitPrice && price.compareTo(stopPrice) < 0)
            throw new BusinessEx(LOW_BUY_STOP_PRICE);
        if (lastTradePrice.compareTo(expectedPrice) <= 0)
            throw new BusinessEx("To place a Buy OCO order,  the price in LimitOrder must be below the LastTradePrice.");
        if (lastTradePrice.compareTo(stopPrice) >= 0)
            throw new BusinessEx("To place a Buy OCO order,  the trigger price in StopOrder must be above the LastTradePrice.");
    }

    void checkSell(BigDecimal lastTradePrice) throws BusinessEx {
        if (limitPrice && price.compareTo(stopPrice) > 0)
            throw new BusinessEx(HIGH_SELL_STOP_PRICE);
        if (lastTradePrice.compareTo(expectedPrice) >= 0)
            throw new BusinessEx("To place a Sell OCO order,  the price in LimitOrder must be above the LastTradePrice.");
        if (lastTradePrice.compareTo(stopPrice) <= 0)
            throw new BusinessEx("To place a Sell OCO order,  the trigger price in StopOrder must be below the LastTradePrice.");
    }

    @Override
    void checkAndPrepare() throws BusinessEx {
        Market market = ctx.getMarket(productId);
        if (market == null)
            throw new BusinessEx(NO_MARKET_INFO);
        BigDecimal lastTradePrice = market.getLastTradePrice();
        if (lastTradePrice == null)
            throw new BusinessEx(NO_LAST_TRADE_PRICE);
        if (side == OrderSide.BUY) {
            checkBuy(lastTradePrice);
        } else {
            checkSell(lastTradePrice);
        }
    }

    @Override
    void beforeModify(NewOrderSingle modify) throws TradingException {
        if (triggered) {
            BigDecimal newStopPrice = modify.getTriggerPrice();
            if (!Objects.equals(newStopPrice, stopPrice)) {
                throw new TradingException(ErrorCode.BUSINESS_ERROR, MODIFY_TRIGGER_PRICE);
            }
            QIOCO oco = modify.getQiOCO();
            // full fields replacement
            if (oco != null) {
                BigDecimal newExpectedPrice = oco.getExpectedPrice();
                if (!Objects.equals(newExpectedPrice, expectedPrice)) {
                    throw new TradingException(ErrorCode.BUSINESS_ERROR, MODIFY_TRIGGER_PRICE);
                }
            }
        }
    }

    /**
     * If modification succeeds, modify the child order, if needed, at the same time.
     *
     * <P>Despite the replacement request is sent, it cannot be guaranteed to be successful.
     */
    @Override
    String setSpecialProperties(NewOrderSingle nos) {
        stopPrice = nos.getTriggerPrice();
        expectedPrice = nos.getQiOCO().getExpectedPrice();
        return null;
    }

    @Override
    void start() {
        placeOrder();
    }

    /**
     * OCO cannot requeue itself into the watcher queue. Behaviours of an OCO cannot be regarded as
     * an atomic operation. Specifically, placing an expected order, cancelling the expected order,
     * and placing a protected order are 3 independent of each other.
     *
     * <P> When the expected order is rejected by limiter, retry to place the limited order;
     * <P> When the protected order is rejected, similarly do with the protected one.
     */
    @Override
    void retryOnLimiter(String childId) {
        placeOrder();
    }

    @Override
    void onFailedOrder() {
        if (triggered) {
            terminate(SmartOrderState.STOPPED);
        } else {
            state = SmartOrderState.PAUSED;
        }
    }

    @Override
    Map<String, Object> uniqueFields() {
        Map<String, Object> map = new HashMap<>();
        map.put(EXPECTED_PRICE, expectedPrice);
        map.put(STOP_PRICE, stopPrice);
        map.put(FIELD_TRIGGERED, triggered);
        return map;
    }

    @Override
    int typeForNewOrder() {
        return triggered ? super.typeForNewOrder() : OrderType.ORDER_TYPE_LIMIT;
    }

    @Override
    void reportUnique(OrderReport report, NewOrderSingle nos) {
        QIOCO oco = new QIOCO();
        oco.setExpectedPrice(expectedPrice);
        nos.setTriggerPrice(stopPrice);
    }

    @Override
    String generateSuffix() {
        return (triggered ? "#OCO_P" : "#OCO_E") + UUIDUtil.generate(6);
    }

    @Override
    void completeInnerChildCancellation(Order order) {
        if (cancellingChildren == 0) {
            OrderCancelReplaceRequest crr = this.replace;
            if (crr != null) {
                finishReq();
            } else if (active()) {
                // second half of trigger
                placeOrder();
            }
        }
    }

    @Override
    protected void tryRestore() {
        placeOrder();
    }

    @Override
    void placeOrder() {
        BigDecimal p;
        if (triggered) {
            if (limitPrice) {
                p = price;
            } else {
                p = null;
            }
        } else {
            p = expectedPrice;
        }
        NewOrderSingle req = orderReq(p, quantity - totalTradedQty());
        sendOrderReq(req);
    }

    @Override
    int getType() {
        return SmartOrderType.ONE_CANCEL_THE_OTHER_ORDER;
    }
}
