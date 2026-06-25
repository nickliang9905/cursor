package com.ctpt.risk.business.smartorder;

import com.ctpt.risk.bean.qi.Market;
import com.ctpt.risk.business.smartorder.constant.SmartOrderType;
import com.ctpt.risk.error.ErrorCode;
import com.ctpt.risk.support.BusinessEx;
import com.ctpt.risk.support.UUIDUtil;
import com.ctpt.risk.trading.exceptions.TradingException;
import com.ctpt.risk.trading.protocol.protocolclass.order.NewOrderSingle;
import com.ctpt.risk.trading.protocol.protocolclass.order.OrderReport;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

import static com.ctpt.risk.business.smartorder.SmartOrderConstants.FIELD_TRIGGERED;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.MODIFY_TRIGGER_PRICE;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.TRIGGER_PRICE;

/**
 * MIT(market-if-touched order) is similar with {@link StopOrder stop order} except
 * that it does not care side.
 */
public final class MarketIfTouchedOrder extends MarketWatcher {

    /**
     * The price value at or beyond which the listener generated from this request
     * might be triggered. This value is also involved in the pre-checkAndPrepare.
     * <P>This field is logically distinct from <I>stopPrice</I> in that this field
     * does not care the order side.
     */
    BigDecimal triggerPrice;

    boolean directionUp;

    MarketIfTouchedOrder(SmartOrderContext ctx) {
        super(ctx);
    }

    MarketIfTouchedOrder(SmartOrderContext ctx, NewOrderSingle req) {
        super(ctx, req);
        this.triggerPrice = req.getTriggerPrice();
    }

    @Override
    Map<String, Object> uniqueFields() {
        Map<String, Object> map = new HashMap<>();
        map.put(TRIGGER_PRICE, triggerPrice);
        map.put("directionUp", directionUp);
        map.put(FIELD_TRIGGERED, triggered);
        return map;
    }

    @Override
    synchronized void receive(Market market) {
        BigDecimal lastTradePrice = market.getLastTradePrice();
        if (lastTradePrice == null) {
            return;
        }
        if (directionUp) {
            if (lastTradePrice.compareTo(triggerPrice) < 0) {
                return;
            }
        } else if (lastTradePrice.compareTo(triggerPrice) > 0) {
            return;
        }
        placeOrder();
        triggered = true;
        persist();
    }

    @Override
    void checkAndPrepare() throws BusinessEx {
        if (limitPrice && price == null)
            throw new BusinessEx("null price");
        Market market = ctx.getMarket(productId);
        if (market == null)
            throw new BusinessEx(NO_MARKET_INFO);
        BigDecimal lastTradePrice = market.getLastTradePrice();
        if (lastTradePrice == null)
            throw new BusinessEx(NO_LAST_TRADE_PRICE);
        if (lastTradePrice.equals(triggerPrice))
            throw new BusinessEx(formatEqualTriggerLtp(lastTradePrice));
        this.directionUp = lastTradePrice.compareTo(triggerPrice) < 0;
    }

    String formatEqualTriggerLtp(BigDecimal lastTradePrice) {
        return "To place a MIT order, the trigger price cannot be equal to the LastTradePrice: " + lastTradePrice.toPlainString();
    }

    @Override
    void beforeModify(NewOrderSingle modify) throws TradingException {
        if (modify.isLimitPrice() && modify.getPrice() == null) {
            throw new TradingException(ErrorCode.BUSINESS_ERROR, "null price");
        }
        if (triggered) {
            BigDecimal tp = modify.getTriggerPrice();
            if (!Objects.equals(tp, this.triggerPrice)) {
                throw new TradingException(ErrorCode.BUSINESS_ERROR, MODIFY_TRIGGER_PRICE);
            }
        }
    }

    @Override
    String setSpecialProperties(NewOrderSingle nos) {
        if (triggered)
            return null;
        BigDecimal tp = nos.getTriggerPrice();
        Market market = ctx.getMarket(nos.getProductId());
        if (market == null)
            return NO_MARKET_INFO;
        BigDecimal lastTradePrice = market.getLastTradePrice();
        if (lastTradePrice == null)
            return NO_LAST_TRADE_PRICE;
        if (lastTradePrice.equals(tp)) {
            return formatEqualTriggerLtp(lastTradePrice);
        }
        this.directionUp = lastTradePrice.compareTo(tp) < 0;
        this.triggerPrice = tp;
        return null;
    }

    @Override
    void reportUnique(OrderReport report, NewOrderSingle nos) {
        nos.setTriggerPrice(triggerPrice);
    }

    @Override
    String generateSuffix() {
        return "#MIT_" + UUIDUtil.generate(6);
    }

    @Override
    int getType() {
        return SmartOrderType.MARKET_IF_TOUCHED_ORDER;
    }
}
