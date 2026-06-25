package com.ctpt.risk.business.smartorder;

import com.ctpt.risk.bean.qi.Market;
import com.ctpt.risk.bean.qi.consts.OrderSide;
import com.ctpt.risk.business.smartorder.constant.SmartOrderState;
import com.ctpt.risk.business.smartorder.constant.SmartOrderType;
import com.ctpt.risk.support.CommonUtil;
import com.ctpt.risk.support.UUIDUtil;
import com.ctpt.risk.trading.bo.Order;
import com.ctpt.risk.trading.protocol.protocolclass.enums.OrderType;
import com.ctpt.risk.trading.protocol.protocolclass.order.NewOrderSingle;
import com.ctpt.risk.trading.protocol.protocolclass.order.OrderReport;
import com.ctpt.risk.trading.protocol.protocolclass.order.basebo.IcebergDisplay;
import com.ctpt.risk.trading.protocol.protocolclass.order.basebo.QIIceberg;
import lombok.extern.slf4j.Slf4j;
import qit.protobuf.reference.common.TickSizeOuterClass;
import qit.protobuf.trading.order.NewOrderSingleOuterClass;

import java.math.BigDecimal;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;

import static com.ctpt.risk.business.smartorder.SmartOrderConstants.DISPLAY_QTY;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.OFFSET;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.PRICE_STRATEGY;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.VARIANCE;

@Slf4j
public class Iceberg extends SmartOrder {

    // enums for displayQty.type
    private static final int QUANTITY = 0; // else RATE = 1

    /**
     * value (the higher 32 bits) and type (the lower 32 bits)
     */
    long displayQty;

    NewOrderSingleOuterClass.PriceStrategyType priceStrategy;

    /**
     * 50 -> 50%
     */
    Integer variance;

    /**
     * valid in priceType of LTP, ASK, BID, indicating the offset towards preferred price
     */
    Integer offset;

    Iceberg(SmartOrderContext ctx) {
        super(ctx);
    }

    Iceberg(SmartOrderContext ctx, NewOrderSingle nos) {
        super(ctx, nos);
        setSpecialProperties(nos);
    }

    /**
     * Generate next order if the remained quantity is positive.
     *
     * <P>If this iceberg has already been exhausted, mark it as DONE.
     *
     * <P>If this operation fails, this iceberg will be cancelled via setting state bit and errorMsg.
     */
    private synchronized void nextOrder() {
        if (terminated())
            return;
        // generate a new order on filled report if uncompleted
        int remain = quantity - totalTradedQty();
        if (remain <= 0) {
            terminate(SmartOrderState.DONE);
            return;
        }
        int value = (int) (displayQty >>> 32);
        long type = displayQty & 0xffffffffL;
        int placeQty = type == QUANTITY ? value : value * quantity / 100;
        if (placeQty == 0) { // adjust
            placeQty = 1;
        }
        if (variance != null) {
            int delta = placeQty * variance / 100;
            if (delta > 0) {
                placeQty = new SecureRandom().nextInt(delta << 1) + placeQty - delta;
            }
        }
        if (placeQty > remain) {
            placeQty = remain;
        }
        BigDecimal price = computePrice();
        if (price == null) {
            log.warn("[iceberg compute price] null price");
            errorMsg = "unable to compute price.";
            terminate(SmartOrderState.STOPPED);
        } else {
            NewOrderSingle req = orderReq(price, placeQty);
            sendOrderReq(req);
        }
    }

    @Override
    protected void doArrange() {
        state = SmartOrderState.RUNNING;
        nextOrder();
    }

    @Override
    protected void tryRestore() {
        nextOrder();
    }

    @Override
    String setSpecialProperties(NewOrderSingle nos) {
        QIIceberg qib = nos.getQiIceberg();
        IcebergDisplay display = qib.getDisplayQty();
        this.displayQty = (long) display.getValue() << 32 | display.getType().ordinal();
        this.priceStrategy = qib.getPriceStrategy();
        this.variance = qib.getVariance();
        this.offset = qib.getOffset();
        return null;
    }

    @Override
    void placeOrder() {
        nextOrder();
    }

    /**
     * Go on with next order on a FILLED report.
     * <p>
     * There might be a concurrent problem if we directly do this without further check on {@link #state}.
     * If the child order is FILLED just after this iceberg is cancelled by user (in which case it means
     * the cancellation falls behind the FILLED report), we cannot go on with a next order.
     * <p>
     * Although it seems enough to check the CANCELLED bit only, we check REJECTED and FILLED bits as well
     * by calling {@link #terminated()} to allow compatibilities for possible extensions in the future.
     */
    @Override
    void afterAnOrderFilled(Order order) {
        nextOrder();
    }

    @Override
    int getType() {
        return SmartOrderType.ICEBERG;
    }

    private BigDecimal fetchPrice0() {
        if (priceStrategy == NewOrderSingleOuterClass.PriceStrategyType.PRICE_STRATEGY_TYPE_CUSTOM) {
            return price;
        }
        Market market = ctx.getMarket(productId);
        if (market == null) {
            log.warn(NO_MARKET_INFO);
            return null;
        }
        BigDecimal price;
        switch (priceStrategy) {
            case PRICE_STRATEGY_TYPE_LIMIT_HIGH:
                price = market.getHighLimitPrice();
                if (price == null) { // fallback to CP
                    return market.getCounterPrice(side);
                }
                break;
            case PRICE_STRATEGY_TYPE_LIMIT_LOW:
                price = market.getLowLimitPrice();
                if (price == null) { // fallback to CP
                    return market.getCounterPrice(side);
                }
                break;
            case PRICE_STRATEGY_TYPE_CP:
                return market.getCounterPrice(side);
            case PRICE_STRATEGY_TYPE_BID_1:
                return market.fetchBid1();
            case PRICE_STRATEGY_TYPE_ASK_1:
                return market.fetchAsk1();
            case PRICE_STRATEGY_TYPE_MIDDLE:
                return market.middle();
            case PRICE_STRATEGY_TYPE_ORDER:
                return market.orderPrice(side);
            case PRICE_STRATEGY_TYPE_LATEST:
                return market.getLastTradePrice();
            default:
                throw new IllegalArgumentException("bad price strategy");
        }
        return null;
    }

    private BigDecimal computePrice() {
        BigDecimal price = fetchPrice0();
        TickSizeOuterClass.TickSize tickSize;
        // use offset
        if (price == null || offset == null
                || (tickSize = ctx.referenceService().locateTickSize(productId, price)) == null) {
            // do not use offset if corresponding tick is absent
            return price;
        }
        BigDecimal delta = CommonUtil.toBigDecimal(tickSize.getTick()).multiply(new BigDecimal(offset));
        return side == OrderSide.SELL ? price.add(delta) : price.subtract(delta);
    }

    @Override
    Map<String, Object> uniqueFields() {
        Map<String, Object> map = new HashMap<>();
        map.put(DISPLAY_QTY, displayQty);
        map.put(VARIANCE, variance);
        map.put(OFFSET, offset);
        map.put(PRICE_STRATEGY, priceStrategy);
        return map;
    }

    @Override
    void retryOnLimiter(String childId) {
        nextOrder();
    }

    @Override
    void reportUnique(OrderReport report, NewOrderSingle nos) {
        QIIceberg data = new QIIceberg();
        data.setVariance(variance);
        data.setOffset(offset);
        data.setPriceStrategy(priceStrategy);
        IcebergDisplay display = new IcebergDisplay();
        display.setType(NewOrderSingleOuterClass.NumberType.forNumber((int) displayQty));
        display.setValue((int) (displayQty >>> 32));
        data.setDisplayQty(display);
        nos.setQiIceberg(data);
    }

    @Override
    String generateSuffix() {
        return "#IB_" + UUIDUtil.generate(6);
    }

    @Override
    int typeForNewOrder() {
        return OrderType.ORDER_TYPE_LIMIT;
    }
}
