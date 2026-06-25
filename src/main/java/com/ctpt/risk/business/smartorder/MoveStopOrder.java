package com.ctpt.risk.business.smartorder;

import com.ctpt.risk.bean.qi.Market;
import com.ctpt.risk.bean.qi.consts.OrderSide;
import com.ctpt.risk.business.smartorder.constant.SmartOrderType;
import com.ctpt.risk.error.ErrorCode;
import com.ctpt.risk.support.CommonUtil;
import com.ctpt.risk.support.UUIDUtil;
import com.ctpt.risk.trading.bo.Order;
import com.ctpt.risk.trading.exceptions.TradingException;
import com.ctpt.risk.trading.protocol.protocolclass.order.NewOrderSingle;
import com.ctpt.risk.trading.protocol.protocolclass.order.OrderReport;
import com.ctpt.risk.trading.protocol.protocolclass.order.basebo.QITrailing;
import qit.protobuf.reference.common.TickSizeOuterClass;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;

import static com.ctpt.risk.business.smartorder.SmartOrderConstants.FIELD_TRIGGERED;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.MOVE_PRICE_TICK;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.MOVE_TICK;

/**
 * Move stop order reacts and place an order when the market varies too much.
 * <P>Specifically, a move stop order keeps recording price from market (Min price for "BUY" side
 * and Max price for "SELL" side) on the field {@link #standout} and is triggered when current
 * market price become too far from the "standout". (evaluated by {@link #moveTick})
 */
public final class MoveStopOrder extends MarketWatcher {

    int moveTick;
    int movePriceTick;

    /**
     * Recorded min price for BUY side or max price for "SELL" side.
     */
    BigDecimal standout;

    /**
     * Remember the price of the child order, which might be used on modification on this MoveStopOrder.
     */
    BigDecimal childOrderPrice;

    MoveStopOrder(SmartOrderContext ctx) {
        super(ctx);
    }

    MoveStopOrder(SmartOrderContext ctx, NewOrderSingle req) {
        super(ctx, req);
        QITrailing trailing = req.getQiTrailing();
        this.moveTick = trailing.getMoveTick();
        this.movePriceTick = trailing.getMovePriceTick();
    }

    @Override
    synchronized void receive(Market market) {
        BigDecimal lastTradePrice = market.getLastTradePrice();
        if (lastTradePrice == null)
            return;
        if (standout == null) {
            standout = lastTradePrice; // update standout
            return;
        }
        boolean isBuySide = side == OrderSide.BUY;
        if (isBuySide) {
            if (standout.compareTo(lastTradePrice) > 0) {
                standout = lastTradePrice;
                return;
            }
        } else if (standout.compareTo(lastTradePrice) < 0) {
            standout = lastTradePrice;
            return;
        }
        TickSizeOuterClass.TickSize tickSize = ctx.referenceService().locateTickSize(productId, lastTradePrice);
        if (tickSize == null) {
            return;
        }
        BigDecimal tickPrice = CommonUtil.toBigDecimal(tickSize.getTick());
        if (isBuySide) {
            if (lastTradePrice.subtract(standout).compareTo(tickPrice.multiply(new BigDecimal(moveTick))) < 0) {
                return;
            }
        } else if (standout.subtract(lastTradePrice).compareTo(tickPrice.multiply(new BigDecimal(moveTick))) < 0) {
            return;
        }
        // compute price
        BigDecimal price;
        if (!limitPrice) {
            price = null; // no need to set price for MARKET order
        } else if (isBuySide) {
            price = tickPrice.multiply(new BigDecimal(movePriceTick)).add(lastTradePrice);
        } else { // sell side
            price = lastTradePrice.subtract(tickPrice.multiply(new BigDecimal(movePriceTick)));
        }
        placeOrder(price, quantity);
        triggered = true;
        persist();
    }

    @Override
    void checkAndPrepare() {
        Market market = ctx.getMarket(productId);
        if (market != null) {
            BigDecimal lastTradePrice = market.getLastTradePrice();
            if (lastTradePrice != null) {
                standout = lastTradePrice;
            }
        }
    }

    @Override
    void beforeModify(NewOrderSingle nos) throws TradingException {
        if (triggered) {
            int newMoveTick = nos.getQiTrailing().getMoveTick();
            if (moveTick != newMoveTick) {
                throw new TradingException(ErrorCode.BUSINESS_ERROR,
                        "Move tick cannot be modified after it has been triggered.");
            }
        }
    }

    @Override
    String setSpecialProperties(NewOrderSingle nos) {
        QITrailing trailing = nos.getQiTrailing();
        this.moveTick = trailing.getMoveTick();
        this.movePriceTick = trailing.getMovePriceTick();
        return null;
    }

    @Override
    Map<String, Object> uniqueFields() {
        Map<String, Object> map = new HashMap<>();
        map.put(MOVE_TICK, moveTick);
        map.put(MOVE_PRICE_TICK, movePriceTick);
        map.put("standout", standout);
        map.put("childOrderPrice", childOrderPrice);
        map.put(FIELD_TRIGGERED, triggered);
        return map;
    }

    /**
     * Called only when placing a child after another is cancelled.
     */
    @Override
    BigDecimal priceForChild() {
        return childOrderPrice;
    }

    @Override
    void reportUnique(OrderReport report, NewOrderSingle nos) {
        QITrailing trailing = new QITrailing();
        trailing.setMovePriceTick(movePriceTick);
        trailing.setMoveTick(moveTick);
    }

    @Override
    String generateSuffix() {
        return "#MSO_" + UUIDUtil.generate(6);
    }

    @Override
    void childEstablished(Order child) {
        children.add(child);
        // remember child order price
        childOrderPrice = child.getPrice();
    }

    @Override
    int getType() {
        return SmartOrderType.MOVE_STOP_ORDER;
    }

    @Override
    protected void tidy() {
        standout = null;
    }
}
