package com.ctpt.risk.business.smartorder;

import com.ctpt.risk.bean.qi.Market;
import com.ctpt.risk.business.smartorder.constant.SmartOrderState;
import com.ctpt.risk.support.BusinessEx;
import com.ctpt.risk.trading.protocol.protocolclass.order.NewOrderSingle;
import lombok.extern.slf4j.Slf4j;

import java.math.BigDecimal;

/**
 * A smart order that reacts to market messages.
 *
 * <p>Market watchers register themselves with the {@link SmartOrderContext} and
 * are fed market snapshots through {@link #onMarketMsg(Market)}.
 */
@Slf4j
public abstract class MarketWatcher extends SmartOrder {

    /**
     * True if already triggered.
     */
    boolean triggered;

    MarketWatcher(SmartOrderContext ctx) {
        super(ctx);
    }

    MarketWatcher(SmartOrderContext ctx, NewOrderSingle rawData) {
        super(ctx, rawData);
    }

    synchronized void onMarketMsg(Market market) {
        if (state.active()) {
            try {
                receive(market);
            } catch (Exception e) {
                log.error("[MarketWatcher.onMarketMsg] failed: {}", e.getMessage());
            }
        }
    }

    synchronized boolean decayed() {
        return terminated() || triggered;
    }

    @Override
    void retryOnLimiter(String childId) {
        triggered = false;
        ctx.register(this);
    }

    /**
     * Receive the given market message.
     *
     * <P>This method must be short and fast because it may block other operations.
     * <P>This method is in general supposed to be called within a synchronized block.
     */
    abstract void receive(Market market);

    /**
     * Arrange this market watcher before it enters the watcher registry.
     *
     * <P>This method should only be called when creating a new watcher.
     */
    @Override
    protected void doArrange() {
        try {
            checkAndPrepare();
        } catch (BusinessEx e) {
            this.errorMsg = e.getMessage();
            terminate(SmartOrderState.REJECTED);
            return;
        }
        state = SmartOrderState.RUNNING;
        start();
        ctx.register(this);
    }

    @Override
    synchronized void tryPause() {
        if (!triggered) {
            super.tryPause();
        }
    }

    /**
     * A hook for subclasses to do some specialized work during {@code doArrange()}.
     */
    void start() {
    }

    /**
     * Checks whether this market watcher is illegal and do some preparation before execution.
     *
     * @throws BusinessEx with errorMsg if failed
     */
    abstract void checkAndPrepare() throws BusinessEx;

    /**
     * @return {@code true} if the last trade price has reached the given stop price for the side.
     */
    static boolean stopPriceReached(Market market, boolean buySide, BigDecimal stopPrice) {
        BigDecimal lastTradePrice = market.getLastTradePrice();
        if (lastTradePrice == null)
            return false;
        if (buySide) {
            return lastTradePrice.compareTo(stopPrice) >= 0;
        } else {
            return lastTradePrice.compareTo(stopPrice) <= 0;
        }
    }
}
