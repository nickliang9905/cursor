package com.ctpt.risk.business.smartorder;

import com.ctpt.risk.bean.qi.*;
import com.ctpt.risk.bean.qi.consts.*;
import com.ctpt.risk.business.smartorder.constant.SmartOrderState;
import com.ctpt.risk.business.smartorder.constant.SmartOrderType;
import com.ctpt.risk.business.smartorder.vo.TimePlan;
import com.ctpt.risk.support.BusinessEx;
import com.ctpt.risk.support.CommonUtil;
import com.ctpt.risk.trading.bo.Order;
import com.ctpt.risk.trading.bo.Trade;
import com.ctpt.risk.trading.protocol.protocolclass.enums.OrderType;
import com.ctpt.risk.trading.protocol.protocolclass.order.NewOrderSingle;
import com.ctpt.risk.trading.protocol.protocolclass.order.OrderCancelReplaceRequest;
import com.ctpt.risk.trading.protocol.protocolclass.order.OrderReport;
import com.ctpt.risk.trading.protocol.protocolclass.order.basebo.QITWAP;
import io.netty.util.internal.StringUtil;
import lombok.extern.slf4j.Slf4j;
import qit.protobuf.reference.common.TickSizeOuterClass;
import qit.protobuf.trading.order.NewOrderSingleOuterClass;

import javax.annotation.Nullable;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static com.ctpt.risk.business.smartorder.SmartOrderConstants.END;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.PARTITION_STYLE;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.PARTITION_VALUE;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.START;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.TRADING_STYLE;

/**
 * A TWAP (Time Weighted Average Price) order allows partition on this order within a trading day.
 * <P> This class provides 2 {@link #partitionStyle partitionStyles}:
 * <P> 1. by {@code interval}, with the quantity per share automatically adjusted
 * <P> 2. by {@code share}, with the interval automatically adjusted
 * <P> There is also an extra style {@code default}, which is a convenient
 * use of "interval: 1 second".
 * <P> Whichever style uses extracted trading durations that this TWAP order could exactly execute on.
 */
@Slf4j
public final class TWAP extends SmartOrder {

    static final String INSUFFICIENT_TIME = "Insufficient time for TWAP execution. ";
    static final String BAD_START_END = "The start time is later than the end time.";

    private static final BigDecimal DEFAULT_EXECUTE_TICK_SIZE = new BigDecimal(3);

    /**
     * the last time duration that is considered invalid for a trading day
     */
    private static final int INVALID_SECOND = 15;

    // user-provided fields
    long start;
    long end;
    NewOrderSingleOuterClass.TradingStyle tradingStyle;
    NewOrderSingleOuterClass.PartitionStyle partitionStyle;
    int partitionValue;

    // inner logic fields
    List<Stage> timetable;

    /**
     * pointer to next stage
     */
    int executeIndex;

    TWAP(SmartOrderContext ctx) {
        super(ctx);
    }

    TWAP(SmartOrderContext ctx, NewOrderSingle nos) {
        super(ctx, nos);
        QITWAP twap = nos.getQiTWAP();
        start = twap.getStart();
        end = twap.getEnd();
        if (start >= end) {
            errorMsg = BAD_START_END;
            terminate(SmartOrderState.REJECTED);
        }
        partitionStyle = twap.getPartitionStyle();
        tradingStyle = twap.getTradingStyle();
        partitionValue = twap.getPartitionValue();
    }

    private ArrayList<long[]> cut(long start, long end, long[] duration) {
        ArrayList<long[]> result = new ArrayList<>();
        int i = 1;
        // find the first "right" greater than start
        while (duration[i] <= start) {
            ++i;
        }
        start = Math.max(start, duration[i - 1]);
        // move to end
        while (duration[i] < end) {
            result.add(new long[]{start, duration[i]});
            if (++i < duration.length) {
                // forward to right after assignment of left
                start = duration[i++];
            } else {
                // drop the part later than last right
                return result;
            }
        }
        // add final possible part [start, end]
        if (start < end) {
            result.add(new long[]{start, end});
        }
        return result;
    }

    private Segments makeSegments(String contract) throws BusinessEx {
        long now = System.currentTimeMillis();
        long e = this.end;
        if (e <= now)
            throw new BusinessEx(INSUFFICIENT_TIME);
        // extract segments from duration
        long[] duration = ctx.referenceService().getDurationByProductId(contract);
        int len = duration.length;
        if (len == 0)
            throw new BusinessEx("Missing trading duration: " + contract);
        else if (e <= duration[0])
            throw new BusinessEx("End time cannot be earlier than DayOpen time.");
        long fence = duration[len - 1] - 1000L * INVALID_SECOND;
        duration[len - 1] = fence;
        long s = Math.max(this.start, now);
        if (s >= fence)
            throw new BusinessEx(INSUFFICIENT_TIME);
        // we ensured "s < tail and e > head" above and
        // that result contains at least 2 element (1 duration) via for-loop below
        ArrayList<long[]> result = cut(s, Math.min(e, fence), duration);
        if (result.isEmpty()) {
            throw new BusinessEx(INSUFFICIENT_TIME);
        }
        return new Segments(result);
    }

    /**
     * Compute/recompute time plan for this TWAP.
     *
     * <P>This method should be used in 3 cases:
     * <P> 1. right after the creation of this TWAP
     * <P> 2. right after a replacement of this TWAP
     * <P> 3. right after a restoration of this TWAP
     */
    void init(int total) throws BusinessEx {
        // compute the quantity to be TWAPed
        int remain = total - occupiedQty();
        if (remain <= 0)
            throw new BusinessEx("TWAP quantity exhausted");
        Segments segments = makeSegments(productId);
        List<Stage> list;
        switch (partitionStyle) {
            case PARTITION_STYLE_DEFAULT:
                list = segments.partitionByInterval(1, remain, total);
                break;
            case PARTITION_STYLE_INTERVAL:
                list = segments.partitionByInterval(partitionValue, remain, total);
                break;
            case PARTITION_STYLE_SHARE:
                list = segments.partitionByShare(partitionValue, remain, total);
                break;
            default:
                throw new IllegalArgumentException("Invalid partition style: " + partitionStyle); // impossible
        }
        if (list.isEmpty()) {
            // this is possible when execution time is less than 1 second
            throw new BusinessEx(INSUFFICIENT_TIME);
        }
        updateTimetable(list);
    }

    /**
     * This method should never modify {@link #executeIndex}.
     *
     * <P>{@code TryArrange} for a TWAP can be called not only when the TWAP is firstly started,
     * but when {@code setSpecialProperties} or when {@code restore}, because under these situations a TWAP
     * must be recalculated.
     */
    @Override
    protected synchronized void doArrange() {
        try {
            init(quantity);
        } catch (BusinessEx e) { // timetable might be null
            this.errorMsg = e.getMessage();
            if (state == SmartOrderState.NEW)
                terminate(SmartOrderState.REJECTED);
            return;
        }
        if (executeIndex >= timetable.size()) {
            return;
        }
        state = SmartOrderState.RUNNING;
        ctx.onTimePlan(new TimePlan(timetable, clientOrderId, account, operator));
        Stage stage = timetable.get(executeIndex);
        long delay = stage.getStartTime() - System.currentTimeMillis();
        task = ctx.scheduler().schedule(this::execute, delay, TimeUnit.MILLISECONDS);
    }

    /**
     * Though structurally unnecessary, this method is declared {@code synchronized} to emphasize
     * the thread safety this method requires. (It's horrible if the executeIndex is changing when
     * this method proceeds)
     */
    private synchronized void updateTimetable(List<Stage> list) {
        if (timetable == null || executeIndex == 0) {
            timetable = list;
        } else {
            // concat
            ArrayList<Stage> newList = new ArrayList<>(executeIndex + list.size());
            newList.addAll(timetable.subList(0, executeIndex));
            newList.addAll(list);
            timetable = newList;
        }
    }

    synchronized void execute() {
        if (task == null) { // possible due to a race against tryPause/tryCancel
            // this step guarantees that leaked tasks end correctly
            return;
        }
        if (!active() || executeIndex >= timetable.size()) { // recheck is necessary
            // must null out task field
            // this task might be fake (due to contention against executor)
            task = null;
            return;
        }
        try {
            BigDecimal price = fetchPrice();
            if (price == null) {     // 未获取到行情，停止TWAP
                terminate(SmartOrderState.STOPPED);
                errorMsg = "";
                persist();
                sendReport();
                return;
            }
            Stage stage = timetable.get(executeIndex);
            NewOrderSingle req = orderReq(price, stage.getQuantity());
            stage.orderId = req.getClientOrderId();
            sendOrderReq(req);
            // add daemon task
            long delay = stage.getEndTime() - System.currentTimeMillis();
            ctx.scheduler().schedule(() -> defaultDaemonStrategy(stage), delay, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            log.warn(e.getMessage());
        } finally {
            if (++executeIndex < timetable.size()) {
                Stage stage = timetable.get(executeIndex);
                long delay = stage.getStartTime() - System.currentTimeMillis();
                task = ctx.scheduler().schedule(this::execute, delay, TimeUnit.MILLISECONDS);
            } else {
                task = null;
            }
        }
    }

    private void defaultDaemonStrategy(Stage stage) {
        OrderCancelReplaceRequest req;
        synchronized (this) {
            if (!active() || !stage.daemonValid || stage.getQuantity() - stage.traded <= 0)
                return;
            if (isSupportMarketOrder(productId)) {
                req = replaceReq(null, stage);
                req.getSingle().setOrderType(OrderType.ORDER_TYPE_MARKET);
            } else {
                Market market = ctx.getMarket(productId);
                if (market == null) {
                    log.warn("missing market info. TWAP: {}, contract: {}", clientOrderId, productId);
                    return;
                }
                TickSizeOuterClass.TickSize tickSize
                        = ctx.referenceService().locateTickSize(productId, market.getLastTradePrice());
                if (tickSize == null) {
                    log.error("TWAP abnormal: TickSize is null, TWAP: {}, contract: {}", clientOrderId, productId);
                    return;
                }
                BigDecimal counterPrice = market.getCounterPrice(side);
                BigDecimal newPrice;
                if (counterPrice == null) {
                    log.error("TWAP abnormal: missing counter price. TWAP: {}, contract: {}", clientOrderId, productId);
                    return;
                } else {
                    BigDecimal nTicks = CommonUtil.toBigDecimal(tickSize.getTick()).multiply(DEFAULT_EXECUTE_TICK_SIZE);
                    newPrice = side == OrderSide.BUY
                            ? counterPrice.add(nTicks)
                            : counterPrice.subtract(nTicks);
                    newPrice = market.withinRange(newPrice);
                }
                req = replaceReq(newPrice, stage);
            }
        }
        // send request after releasing the lock of this TWAP
        ctx.sendReplaceReq(req);
    }

    /**
     * This operation does not entail modification on {@link #cancellingChildren}.
     */
    private OrderCancelReplaceRequest replaceReq(BigDecimal price, Stage stage) {
        OrderCancelReplaceRequest req = new OrderCancelReplaceRequest();
        // specified clientOrderId
        req.setClientOrderId(stage.orderId);
        NewOrderSingle nos = new NewOrderSingle();
        nos.setSource(OrderSource.SMART_ORDER);
        nos.setQuantity(stage.getQuantity());
        nos.setPrice(price);
        nos.setOrderType(typeForNewOrder());
        nos.setMissionOrderId(missionId);
        nos.setSide(side);
        nos.setTimeInForce(TimeInForce.GOOD_FOR_DAY); // must be DAY for TWAP
        nos.setAccount(account);
        nos.setProductId(productId);
        req.setSingle(nos);
        return req;
    }

    void retryOnLimiter(String childId) {
        BigDecimal price = fetchPrice();
        if (price == null) {
            terminate(SmartOrderState.STOPPED);
            errorMsg = NO_MARKET_INFO;
            persist();
            sendReport();
            return;
        }
        Stage stage = route(childId);
        NewOrderSingle req = orderReq(price, stage.getQuantity());
        req.setClientOrderId(childId); // use the same one
        sendOrderReq(req);
    }

    boolean isSupportMarketOrder(String productId) {
        String exchange = productId.split(":")[0];
        if (StringUtil.isNullOrEmpty(exchange)) {
            throw new IllegalArgumentException("abnormal productId " + productId);
        }
        return ctx.marketOrderSupported(exchange);
    }

    private @Nullable BigDecimal fetchPrice() {
        Market market = ctx.getMarket(productId);
        if (market == null) {
            log.error("TWAP execution failed {}, cause: missing market info {}", clientOrderId, productId);
            return null;
        }
        if (tradingStyle == NewOrderSingleOuterClass.TradingStyle.TRADING_STYLE_AGGRESSIVE) {
            // 对手价
            BigDecimal counterPrice = market.getCounterPrice(side);
            if (counterPrice != null) {
                return counterPrice;
            }
        }
        // 默认价格
        return market.getTwapDefaultPrice(side, price -> ctx.referenceService().locateTickSize(productId, price));
    }

    @Override
    protected void tryRestore() {
        doArrange();
        if (errorMsg != null) {
            terminate(SmartOrderState.STOPPED);
        }
    }

    @Override
    void beforePause() {
        if (task != null) {
            // must interrupt in case of a possibly blocked running task
            if (!task.cancel(true)) {
                log.error("[TWAP-beforePause] fail to cancel task"); // never expected to happen
            }
            task = null; // help GC
        }
    }

    @Override
    String generateSuffix() { // return the 'current' child
        return "#TW_" + executeIndex; // cannot use random UUID because this index might help locate stage
    }

    @Override
    String newChildId() { // TWAP does not use random UUID
        return clientOrderId + generateSuffix();
    }

    @Override
    int getType() {
        return SmartOrderType.TWAP;
    }

    @Override
    Map<String, Object> uniqueFields() {
        Map<String, Object> map = new HashMap<>();
        map.put(START, start);
        map.put(END, end);
        map.put(PARTITION_STYLE, partitionStyle);
        map.put(PARTITION_VALUE, partitionValue);
        map.put(TRADING_STYLE, tradingStyle);
        // only executed stages are persisted
        if (timetable != null) {
            map.put("timetable", timetable.subList(0, executeIndex));
        }
        return map;
    }

    @Override
    void reportUnique(OrderReport report, NewOrderSingle nos) {
        QITWAP data = new QITWAP();
        data.setStart(start);
        data.setEnd(end);
        data.setPartitionStyle(partitionStyle);
        data.setTradingStyle(tradingStyle);
        nos.setQiTWAP(data);
        report.setBenchmarkQty(getBenchmark());
        if (!terminated()) {
            report.setExecuteInterval(computeExecuteInterval());
        }
    }

    /**
     * (carried here from earlier version)
     */
    private long computeExecuteInterval() {
        if (timetable == null || timetable.isEmpty())
            return 0;
        long interval;
        if (timetable.size() == 1)
            interval = timetable.get(0).getEndTime() - timetable.get(0).getStartTime();
        else if (executeIndex >= timetable.size() - 2)
            interval = timetable.get(timetable.size() - 1).getStartTime() - timetable.get(timetable.size() - 2).getStartTime();
        else
            interval = timetable.get(executeIndex + 1).getStartTime() - timetable.get(executeIndex).getStartTime();
        return interval / 1000;
    }

    private int getBenchmark() {
        if (executeIndex == 0 || timetable == null || timetable.isEmpty()) {
            return 0;
        }
        return timetable.get(executeIndex - 1).getAccumulate();
    }

    @Override
    void onTrade(Order order, Collection<Trade> trades) {
        Stage stage = route(order.getClientOrderId());
        stage.onTrade(trades);
        super.onTrade(order, trades);
    }

    @Override
    void completeInnerChildCancellation(Order order) {
        OrderCancelReplaceRequest crr = this.replace;
        if (crr == null) {
            afterCancelled();
        } else {
            String errorMsg = modify0(crr);
            if (errorMsg != null) {
                this.errorMsg = errorMsg;
                terminate(SmartOrderState.STOPPED);
            }
        }
    }

    /**
     * Modification for a TWAP is relatively complicated.
     * It is done without any pause or cancellation, thus multithreading-safety must be guaranteed.
     * Failure on cancellation of scheduled task must be properly treated.
     * <P>If the cancellation of task fails, assignment on field 'task' might become unpredictable. Anyhow,
     * this case is supposed to be rare, thus we simply let this request fails and inform user.
     */
    @Override
    String setSpecialProperties(NewOrderSingle nos) {
        // TWAP entails re-check
        QITWAP twap = nos.getQiTWAP();
        long s = twap.getStart();
        long e = twap.getEnd();
        if (s >= e) {
            return BAD_START_END;
        }
        if (e <= System.currentTimeMillis()) {
            return "Illegal end time";
        }
        if (task != null) {
            if (!task.cancel(false)) {
                return "System busy, please retry later"; // do not null out task!
            }
            task = null; // help GC
        }
        start = s;
        end = e;

        partitionStyle = twap.getPartitionStyle();
        partitionValue = twap.getPartitionValue();
        tradingStyle = twap.getTradingStyle();
        if (active()) {
            try {
                init(nos.getQuantity());
            } catch (BusinessEx ex) { // timetable might be null
                String msg = ex.getMessage();
                terminate(SmartOrderState.STOPPED);
                this.errorMsg = msg;
                return msg;
            }
            ctx.onTimePlan(new TimePlan(timetable, clientOrderId, account, operator));
            Stage stage = timetable.get(executeIndex);
            long delay = stage.getStartTime() - System.currentTimeMillis();
            task = ctx.scheduler().schedule(this::execute, delay, TimeUnit.MILLISECONDS);
        }
        return null;
    }

    private Stage route(String orderId) {
        String index = orderId.substring(orderId.indexOf('#') + 4);
        return timetable.get(Integer.parseInt(index));
    }

    // Adapters for earlier version.
    // These methods allow compatibilities of int and string pattern on persisted enum data.

    static NewOrderSingleOuterClass.TradingStyle adaptTradingStyle(Object o) {
        if (o instanceof Integer)
            return NewOrderSingleOuterClass.TradingStyle.forNumber((int) o);
        else {
            switch ((String) o) {
                case "AGGRESSIVE":
                    return NewOrderSingleOuterClass.TradingStyle.TRADING_STYLE_AGGRESSIVE;
                case "DEFAULT":
                default:
                    return NewOrderSingleOuterClass.TradingStyle.TRADING_STYLE_DEFAULT;
            }
        }
    }

    static NewOrderSingleOuterClass.PartitionStyle adaptPartitionStyle(Object o) {
        if (o instanceof Integer)
            return NewOrderSingleOuterClass.PartitionStyle.forNumber((int) o);
        else {
            switch ((String) o) {
                case "INTERVAL":
                    return NewOrderSingleOuterClass.PartitionStyle.PARTITION_STYLE_INTERVAL;
                case "SHARE":
                    return NewOrderSingleOuterClass.PartitionStyle.PARTITION_STYLE_SHARE;
                case "DEFAULT":
                default:
                    return NewOrderSingleOuterClass.PartitionStyle.PARTITION_STYLE_DEFAULT;
            }
        }
    }
}
