package com.ctpt.risk.business.smartorder;

import com.ctpt.risk.bean.qi.Market;
import com.ctpt.risk.error.ErrorCode;
import com.ctpt.risk.support.CommonUtil;
import com.ctpt.risk.trading.exceptions.TradingException;
import com.ctpt.risk.trading.protocol.protocolclass.order.NewOrderSingle;
import lombok.extern.slf4j.Slf4j;
import qit.protobuf.reference.common.TickSizeOuterClass;
import qit.protobuf.trading.order.NewOrderSingleOuterClass;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

import static com.ctpt.risk.business.smartorder.SmartOrderConstants.F_BASE_LINE;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.F_BUY_PRICE_STRATEGY;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.F_BUY_QTY;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.F_CEILING;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.F_FLOOR;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.F_SELL_PRICE_STRATEGY;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.F_SELL_QTY;

/**
 * Common behaviour shared by {@link Grid} and {@link LongGrid}.
 */
@Slf4j
public abstract class AbstractGrid extends MarketWatcher {

    NewOrderSingleOuterClass.PriceStrategyType buyPriceStrategy;
    NewOrderSingleOuterClass.PriceStrategyType sellPriceStrategy;
    int buyQuantity;
    int sellQuantity;
    BigDecimal ceiling;
    BigDecimal floor;
    BigDecimal baseLine;

    // inner runtime fields

    BigDecimal lastMarketPrice;

    AbstractGrid(SmartOrderContext ctx) {
        super(ctx);
    }

    AbstractGrid(SmartOrderContext ctx, NewOrderSingle nos) {
        super(ctx, nos);
    }

    void logNullPrice() {
        log.info("Give up placing order due to null price. ");
    }

    @Override
    void receive(Market market) {
        BigDecimal p = market.getLastTradePrice();
        if (p != null) {
            BigDecimal p0 = this.lastMarketPrice; // previous market price
            this.lastMarketPrice = p; // refresh market
            if (p0 != null) {
                int dir = p.compareTo(p0);
                if (dir > 0) {
                    watchUp(p0, p, market);
                } else if (dir < 0) {
                    watchDown(p0, p, market);
                }
            }
        }
    }

    abstract void watchUp(BigDecimal p0, BigDecimal p, Market market);

    abstract void watchDown(BigDecimal p0, BigDecimal p, Market market);

    BigDecimal moveOntoTick(BigDecimal p, boolean buySide) {
        if (p == null) {
            return null;
        }
        TickSizeOuterClass.TickSize tickSize = ctx.referenceService().locateTickSize(productId, p);
        if (tickSize != null && tickSize.hasTick()) {
            BigDecimal tick = CommonUtil.toBigDecimal(tickSize.getTick());
            BigDecimal r = p.remainder(tick);
            if (r.signum() > 0) {
                if (buySide) {
                    p = p.subtract(r).add(tick);
                } else {
                    p = p.subtract(r);
                }
            }
        }
        return p;
    }

    BigDecimal computePrice(Market market, BigDecimal crossLine, boolean buySide) {
        switch (buySide ? buyPriceStrategy : sellPriceStrategy) {
            case PRICE_STRATEGY_TYPE_BID_1:
                return market.fetchBid1();
            case PRICE_STRATEGY_TYPE_ASK_1:
                return market.fetchAsk1();
            case PRICE_STRATEGY_TYPE_MIDDLE:
                return moveOntoTick(market.middle(), buySide);
            case PRICE_STRATEGY_TYPE_LATEST:
                return market.getLastTradePrice();
            case PRICE_STRATEGY_TYPE_TRIGGER:
                return moveOntoTick(crossLine, buySide);
            default:
                throw new IllegalArgumentException("bad price strategy: " + sellPriceStrategy);
        }
    }

    Map<String, Object> getCommonGridFields() {
        Map<String, Object> map = new HashMap<>();
        map.put(F_BUY_PRICE_STRATEGY, buyPriceStrategy);
        map.put(F_SELL_PRICE_STRATEGY, sellPriceStrategy);
        map.put(F_BUY_QTY, buyQuantity);
        map.put(F_SELL_QTY, sellQuantity);
        map.put(F_CEILING, ceiling);
        map.put(F_FLOOR, floor);
        map.put(F_BASE_LINE, baseLine);
        return map;
    }

    @Override
    boolean filled() {
        return false; // grid is never filled
    }

    @Override
    void onFailedOrder() {
        tryPause(); // grid is pause-able
    }

    @Override
    void retryOnLimiter(String childId) {
        tryPause();
    }

    void checkLifecycleInvariant(NewOrderSingle nos) throws TradingException {
        if (nos.getTimeInForce() != timeInForce
                || !Objects.equals(triggerCancelTime, nos.getTriggerCancelTime())
                || !Objects.equals(triggerCancelDate, nos.getTriggerCancelDate())) {
            throw new TradingException(ErrorCode.BUSINESS_ERROR, "Not allowed to modify lifecycle on grid. ");
        }
    }

    @Override
    void checkQtyOnModification(NewOrderSingle nos) {
        // Grid does not check QTY
    }
}
