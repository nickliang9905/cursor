package com.ctpt.risk.business.smartorder;

import com.ctpt.risk.bean.qi.Market;
import com.ctpt.risk.bean.qi.consts.OrderSide;
import com.ctpt.risk.business.smartorder.constant.SmartOrderType;
import com.ctpt.risk.error.ErrorCode;
import com.ctpt.risk.support.BusinessEx;
import com.ctpt.risk.support.CommonUtil;
import com.ctpt.risk.support.UUIDUtil;
import com.ctpt.risk.trading.exceptions.TradingException;
import com.ctpt.risk.trading.protocol.protocolclass.order.NewOrderSingle;
import com.ctpt.risk.trading.protocol.protocolclass.order.OrderReport;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;

import static com.ctpt.risk.business.smartorder.SmartOrderConstants.FIELD_TRIGGERED;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.HIGH_SELL_STOP_PRICE;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.LOW_BUY_STOP_PRICE;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.MODIFY_TRIGGER_PRICE;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.STOP_PRICE;

/**
 * A stop order serves as a market watcher. The true ordinary order will be placed
 * once the last trade price from market info message reaches set {@link #stopPrice}.
 * It is required stop price must be greater than last trade price of current market
 * on "BUY" side or smaller on "SELL" side.
 */
public class StopOrder extends MarketWatcher {

    /**
     * The price value at or beyond which the listener generated from this request
     * might be triggered. This value is also involved in the pre-checkAndPrepare.
     * <P>This field is logically distinct from TRIGGER_PRICE in <I>MarketIfTouchedOrder</I>
     * in that this field has extra restriction along with order side and is checked
     * with last trade price according to the order side.
     */
    protected BigDecimal stopPrice;

    StopOrder(SmartOrderContext ctx) {
        super(ctx);
    }

    StopOrder(SmartOrderContext ctx, NewOrderSingle req) {
        super(ctx, req);
        this.stopPrice = req.getTriggerPrice();
    }

    private void checkLimitPrice(BigDecimal p, BigDecimal sp) throws BusinessEx {
        if (p == null) {
            throw new BusinessEx("null price");
        }
        if (side == OrderSide.BUY) {
            if (p.compareTo(sp) < 0) {
                throw new BusinessEx(LOW_BUY_STOP_PRICE);
            }
        } else if (p.compareTo(sp) > 0) {
            throw new BusinessEx(HIGH_SELL_STOP_PRICE);
        }
    }

    @Override
    void checkAndPrepare() throws BusinessEx {
        if (limitPrice) {
            checkLimitPrice(price, stopPrice);
        }
        Market market = ctx.getMarket(productId);
        if (market == null)
            throw new BusinessEx(NO_MARKET_INFO);
        BigDecimal lastTradePrice = market.getLastTradePrice();
        if (lastTradePrice == null)
            throw new BusinessEx(NO_LAST_TRADE_PRICE);
        if (side == OrderSide.BUY) {
            if (stopPrice.compareTo(lastTradePrice) <= 0)
                throw new BusinessEx("Stop price must be greater than the last trade price: " + lastTradePrice.toPlainString());
        } else {
            if (stopPrice.compareTo(lastTradePrice) >= 0)
                throw new BusinessEx("Stop price must be smaller than the last trade price: " + lastTradePrice.toPlainString());
        }
    }

    @Override
    synchronized void receive(Market market) {
        if (stopPriceReached(market, side == OrderSide.BUY, stopPrice)) {
            placeOrder();
            triggered = true;
            persist();
        }
    }

    @Override
    void beforeModify(NewOrderSingle modify) throws TradingException {
        if (modify.isLimitPrice() && modify.getPrice() == null)
            throw new TradingException(ErrorCode.BUSINESS_ERROR, "null price");
        BigDecimal sp = modify.getTriggerPrice();
        if (!triggered) {
            modifyCheckNotTriggered(sp, modify);
        } else if (!CommonUtil.same(sp, this.stopPrice)) {
            throw new TradingException(ErrorCode.BUSINESS_ERROR, MODIFY_TRIGGER_PRICE);
        }
    }

    private void modifyCheckNotTriggered(BigDecimal sp, NewOrderSingle modify) throws TradingException {
        Market market = ctx.getMarket(productId);
        if (market == null)
            throw new TradingException(ErrorCode.BUSINESS_ERROR, NO_MARKET_INFO);
        BigDecimal lastTradePrice = market.getLastTradePrice();
        if (lastTradePrice == null)
            throw new TradingException(ErrorCode.BUSINESS_ERROR, NO_LAST_TRADE_PRICE);
        if (modify.getSide() == OrderSide.BUY) {
            if (modify.isLimitPrice() && modify.getPrice().compareTo(sp) < 0)
                throw new TradingException(ErrorCode.BUSINESS_ERROR, LOW_BUY_STOP_PRICE);
            if (sp.compareTo(lastTradePrice) <= 0)
                throw new TradingException(ErrorCode.BUSINESS_ERROR,
                        "Stop price must be greater than the last trade price:" + lastTradePrice.toPlainString());
        } else {
            if (modify.isLimitPrice() && modify.getPrice().compareTo(sp) > 0)
                throw new TradingException(ErrorCode.BUSINESS_ERROR, HIGH_SELL_STOP_PRICE);
            if (sp.compareTo(lastTradePrice) >= 0)
                throw new TradingException(ErrorCode.BUSINESS_ERROR, "Stop price must be smaller than the last trade price:" + lastTradePrice.toPlainString());
        }
    }

    @Override
    String setSpecialProperties(NewOrderSingle nos) {
        this.stopPrice = nos.getTriggerPrice();
        return null;
    }

    @Override
    void reportUnique(OrderReport report, NewOrderSingle nos) {
        nos.setTriggerPrice(stopPrice);
    }

    @Override
    Map<String, Object> uniqueFields() {
        Map<String, Object> map = new HashMap<>();
        map.put(STOP_PRICE, stopPrice);
        map.put(FIELD_TRIGGERED, triggered);
        return map;
    }

    @Override
    String generateSuffix() {
        return "#SO_" + UUIDUtil.generate(6);
    }

    @Override
    int getType() {
        return SmartOrderType.STOP_ORDER;
    }
}
