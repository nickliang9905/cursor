package com.ctpt.risk.business.smartorder;

import com.alibaba.fastjson.JSONObject;
import com.ctpt.risk.bean.qi.*;
import com.ctpt.risk.bean.qi.consts.*;
import com.ctpt.risk.business.lifecycle.Timed;
import com.ctpt.risk.business.smartorder.constant.SmartOrderState;
import com.ctpt.risk.business.smartorder.constant.SmartOrderType;
import com.ctpt.risk.business.systemtradingrecord.ClientInfo;
import com.ctpt.risk.business.smartorder.entity.SmartOrderEntity;
import com.ctpt.risk.error.ErrorCode;
import com.ctpt.risk.support.CommonUtil;
import com.ctpt.risk.trading.bo.Order;
import com.ctpt.risk.trading.bo.OrderEventType;
import com.ctpt.risk.trading.bo.Trade;
import com.ctpt.risk.trading.exceptions.TradingException;
import com.ctpt.risk.trading.intf.MsgSeq;
import com.ctpt.risk.trading.protocol.protocolclass.enums.OrderType;
import com.ctpt.risk.trading.protocol.protocolclass.order.NewOrderSingle;
import com.ctpt.risk.trading.protocol.protocolclass.order.OrderCancelReplaceRequest;
import com.ctpt.risk.trading.protocol.protocolclass.order.OrderCancelRequest;
import com.ctpt.risk.trading.protocol.protocolclass.order.OrderReport;
import com.ctpt.risk.trading.protocol.protocolclass.order.ServerMessage;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.client.RestClientException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static com.ctpt.risk.business.smartorder.SmartOrderConstants.EXPIRE_MESSAGE;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.SYSTEM_ORDER;

/**
 * Base type for every smart order.
 *
 * <p>Formerly an inner class of {@code SmartOrderService}, it now reaches every
 * external collaborator through a {@link SmartOrderContext}, which makes the
 * whole smart-order hierarchy independent of the concrete service.
 */
@Slf4j
public abstract class SmartOrder extends ClientInfo implements Timed, MsgSeq {

    static final long LIMITER_RETRY_DELAY = 666L;
    private static final long REPORT_DELAY_MILLIS = 60L;
    private static final long PERSIST_DELAY_MILLIS = 200L;

    static final String NO_MARKET_INFO = "Cannot get market data";
    static final String NO_LAST_TRADE_PRICE = "Cannot retrieve LastTradePrice from market data";

    /**
     * Collaboration surface used to reach the host environment.
     */
    protected final SmartOrderContext ctx;

    // orderInfo fields
    String productId;
    String account;
    boolean limitPrice;
    int side;
    int openClose;
    int hedgeFlag;
    @Getter
    Integer timeInForce = 0;
    int quantity;
    BigDecimal price;

    // stateless fields

    @Getter
    @Setter
    long seqNum;
    String clientOrderId;
    String operator;
    String missionId;
    long createTime;
    long lastModifiedTime;
    long operationTime;
    int source;
    String errorMsg; // state must be set REJECTED or CANCELLED once errorMsg becomes non-null
    String text;
    String parentOrder;
    // 所属交易日期 yyyy-MM-dd
    String settlementDate;
    // 下单时间
    @Getter
    Long triggerPlacingTime;
    // TIF = GOOD_TILL_DATE 时需要设置, "2024[/-]06[/-]15" "2024[/-]6[/-]15"
    @Getter
    String triggerCancelDate;
    // TIF = GOOD_TILL_TIME 时需要设置, 毫秒时间戳
    @Getter
    Long triggerCancelTime;

    // stateful fields

    SmartOrderState state;

    OrderCancelReplaceRequest replace; // used when modifying

    /**
     * A convenient collection that keeps track of <B>ACTIVE</B> child orders.
     *
     * <P>This collection always serves as a monitor on child order operations.
     *
     * <P>Note that this collection might not include terminated child orders
     * with traded quantity. (like TX or CX) So <B>NEVER</B> use this collection to
     * conduct a <I>traded-quantity related computation</I>.
     */
    Collection<Order> children = new ArrayList<>();

    /**
     * Monitor state for child cancelling.
     *
     * <P>This field describes count of child orders being cancelled by this smart order.
     * If this field is 0, there must be no child order being cancelled by this smart order.
     * But when non-zero, there still might be any child order being cancelled directly by user,
     * which is impossible to prevent.
     */
    int cancellingChildren;
    String owner;

    /**
     * Cached task for delayed report mechanics.
     * <P>This field must be read and written <B>atomically</B>.
     */
    ScheduledFuture<?> reportTask;

    /**
     * Cached task for delayed persistence.
     * <P>This field must be read and written <B>atomically</B>.
     */
    ScheduledFuture<?> persistTask;

    /**
     * Tracking ref to help modify GTT-mechanism for non-TWAP smart orders.
     * Or act as a trigger for TWAP. (TWAP does not support GTT)
     */
    ScheduledFuture<?> task;

    SmartOrder(SmartOrderContext ctx) {
        this.ctx = ctx;
    }

    SmartOrder(SmartOrderContext ctx, NewOrderSingle req) {
        this.ctx = ctx;
        useInputInactive(req);
        triggerPlacingTime = req.getTriggerPlacingTime();
        state = SmartOrderState.INACTIVE;
    }

    void sendOrderReq(NewOrderSingle req) {
        try {
            ctx.simpleOrderExecutor().placeSingleOrder(req);
        } catch (TradingException e) {
            log.error("sendOrderReq: {}", req.getClientOrderId(), e);
        }
    }

    // must be called under lock
    private void setBaseProperties(OrderCancelReplaceRequest future) {
        Long newEnd = future.getTriggerCancelTime();
        if (filled()) {
            terminate(SmartOrderState.DONE);
        } else {
            Long oldEnd = triggerCancelTime;
            if (oldEnd == null) {
                if (newEnd != null)
                    task = ctx.scheduler().schedule(this::gttCancel,
                            newEnd - System.currentTimeMillis(), TimeUnit.MILLISECONDS);
            } else if (newEnd == null) {
                if (task != null) {
                    task.cancel(false); // OK to fail
                    task = null;
                }
            } else if (!newEnd.equals(oldEnd)) {
                if (task != null)
                    task.cancel(false);
                task = ctx.scheduler().schedule(this::gttCancel,
                        newEnd - System.currentTimeMillis(), TimeUnit.MILLISECONDS);
            }
        }
        NewOrderSingle nos = future.getSingle();
        source = nos.getSource();
        text = nos.getText();
        triggerPlacingTime = future.getTriggerPlacingTime();
        triggerCancelTime = newEnd;
        triggerCancelDate = future.getTriggerCancelDate();
        operationTime = lastModifiedTime = System.currentTimeMillis();
    }

    /**
     * Non-null return of this method only indicates a failure on modification. It (always) does not
     * mean that this order is REJECTED or STOPPED. The {@link #errorMsg} field might be null even if
     * this method provides a non-null return.
     */
    final String modify0(OrderCancelReplaceRequest future) {
        String em = setSpecialProperties(future.getSingle());
        if (em == null) {
            setBaseProperties(future);
        }
        return em;
    }

    /**
     * @param er the report of cancelled child order
     */
    void completeInnerChildCancellation(Order er) {
        if (cancellingChildren == 0) {
            finishReq();
        }
    }

    void finishReq() {
        OrderCancelReplaceRequest crr = this.replace;
        this.replace = null;
        if (crr != null) {
            String em = modify0(crr);
            if (em == null) {
                placeOrder();
            } else {
                this.errorMsg = em;
                terminate(SmartOrderState.STOPPED);
            }
        } else {
            afterCancelled();
        }
    }

    synchronized void load(Order child) {
        children.add(child);
    }

    void onOrderEvent(Order order, Collection<Trade> trades, OrderEventType eventType) {
        switch (eventType) {
            case ORDER_NEW:
                childEstablished(order);
                break;
            case ORDER_TRADED:
                onTrade(order, trades);
                break;
            case ORDER_CANCELED:
                onCancelledReport(order); // regarded as real CANCEL (not PENDING_REPLACE)
                break;
            case ORDER_REJECTED:
                onChildRej(order);
                break;
            default:
                // ignored without persistence or report
                return;
        }
        lastModifiedTime = System.currentTimeMillis();
        persist();
        sendReport();
    }

    /**
     * Typically this smart order will be {@code paused} due to rejection on any child order.
     * <p>
     * But if the rejection is of {@code Limiter}, the rejected order might be placed again later.
     */
    void onChildRej(Order child) { // already locked by caller
        if (ErrorCode.LIMIT_REQUEST_ERROR.getCode().equals(child.getErrorCode())) {
            log.info("[limiterRetry] {}", child.getClientOrderId());
            ctx.scheduler().schedule(() -> {
                synchronized (this) {
                    if (active())
                        retryOnLimiter(child.getClientOrderId());
                }
            }, LIMITER_RETRY_DELAY, TimeUnit.MILLISECONDS);
        } else {
            onFailedOrder();
        }
    }

    NewOrderSingle orderReq(BigDecimal price, int quantity) {
        NewOrderSingle nos = new NewOrderSingle();
        nos.setSource(OrderSource.SMART_ORDER);
        nos.setQuantity(quantity);
        nos.setPrice(price);
        nos.setOrderType(typeForNewOrder());
        nos.setMissionOrderId(missionId);
        nos.setSide(side);
        nos.setHedgeFlag(hedgeFlag);
        nos.setOpenClose(openClose);
        nos.setAccount(account);
        nos.setProductId(productId);
        nos.setTimeInForce(timeInForce);
        nos.setTriggerCancelTime(getTriggerCancelTime());
        nos.setTriggerCancelDate(getTriggerCancelDate());
        nos.setClientKey(SYSTEM_ORDER);
        // specified clientOrderId
        nos.setParentOrderId(clientOrderId);
        nos.setClientOrderId(newChildId());
        return nos;
    }

    /**
     * Reaction on limitation of a child order.
     */
    abstract void retryOnLimiter(String childId);

    void onFailedOrder(Report er) {
        terminate(SmartOrderState.STOPPED);
    }

    synchronized void modify(OrderCancelReplaceRequest req) throws TradingException {
        if (state == SmartOrderState.INACTIVE) {
            modifyInactive(req);
            return;
        }
        requireNoChildBeingCancelled();
        String oldProductId = this.productId;
        NewOrderSingle newOrder = req.getSingle();
        String newProductId = newOrder.getProductId();
        if (!newProductId.equals(oldProductId)) {
            throw new TradingException(ErrorCode.BUSINESS_ERROR, "Unsupported modification on productId. ");
        }
        checkQtyOnModification(newOrder);
        beforeModify(newOrder);
        if (needCancelChildWhenModify(req, newOrder) && tryCancelChildren()) {
            this.replace = req; // cache future and pend
        } else {
            modify0(req);
            sendReport();
            persist();
        }
    }

    synchronized void checkExpire(long currentSeconds, Map<String, Integer> config) {
        if (terminated()) return;

        Integer expireMinutes = config.get(CommonUtil.getExchangeCode(productId));
        if (expireMinutes == null || TimeInForce.skipExpireCheck(timeInForce)) return;

        try {
            if (shouldExpireByTime(productId, currentSeconds, expireMinutes)) {
                handleTimeInForceExpire(productId);
            }
        } catch (Exception e) {
            log.error("check smartOrder should expire : {} error: {}", clientOrderId, e.getMessage(), e);
        }
    }

    /**
     * 判断是否到达过期时间
     */
    private boolean shouldExpireByTime(String productId, long nowSeconds, int expireMinutes) {
        long dayClose = ctx.referenceService().getDayCloseByProductId(productId);
        return (dayClose + expireMinutes * 60L) < nowSeconds;
    }

    /**
     * 根据 TimeInForce 类型执行过期逻辑
     */
    private void handleTimeInForceExpire(String productId) {
        int tif = this.timeInForce;
        // 1️ 非 QI_GTX 直接过期
        if (!TimeInForce.isQiGTX(tif)) {
            expireOrder();
            return;
        }
        // 2️ 获取结算日
        String settlementDateStr = ctx.referenceService().getSettlementDate(productId);
        if (settlementDateStr == null) {
            log.error("Product {} has no settlement date", productId);
            return;
        }
        LocalDate sd = LocalDate.parse(settlementDateStr);
        // 3️ QI_GOOD_TILL_DATE
        if (tif == TimeInForce.QI_GOOD_TILL_DATE) {
            LocalDate endDate = CommonUtil.toLocalDate(triggerCancelDate);
            if (!endDate.isAfter(sd)) {
                expireOrder();
            }
            return;
        }
        // 4️ QI_GOOD_TILL_CANCELLED
        if (tif == TimeInForce.QI_GOOD_TILL_CANCELLED) {
            LocalDate lastTradingDay = ctx.referenceService().getLastTradingDayByProductId(productId);
            if (!lastTradingDay.isAfter(sd)) {
                expireOrder();
            }
        }
    }

    /**
     * 通用过期处理
     */
    private void expireOrder() {
        log.info("check smartOrder should expire : {}", clientOrderId);
        terminate(SmartOrderState.STOPPED);
        lastModifiedTime = System.currentTimeMillis();
        errorMsg = EXPIRE_MESSAGE;
        persist();
        sendReport();
    }

    private void modifyInactive(OrderCancelReplaceRequest req) throws TradingException {
        Long start = req.getTriggerPlacingTime();
        if (start == null) {
            throw new TradingException(ErrorCode.BUSINESS_ERROR, "Please activate order manually instead. ");
        } else if (!start.equals(triggerCancelTime)) {
            ScheduledFuture<?> t = task;
            if (t != null && t.cancel(false)) {
                task = ctx.scheduler().schedule(this::activate0,
                        start - System.currentTimeMillis(), TimeUnit.MILLISECONDS);
            } else {
                // give up instead of risk modifying
                throw new TradingException(ErrorCode.BUSINESS_ERROR, "Failed to modify "
                        + req.getClientOrderId() + ", the order might have already been activated");
            }
        }
        triggerPlacingTime = start;
        NewOrderSingle nos = req.getSingle();
        useFields0(nos);
        long now = System.currentTimeMillis();
        lastModifiedTime = now;
        operationTime = now;
    }

    /**
     * This operation differs from {@code activate} in that scheduled task is stopped if any.
     */
    synchronized void forcedActivate() {
        if (state != SmartOrderState.INACTIVE) {
            return; // give up race
        }
        ScheduledFuture<?> t = task;
        if (t != null && t.cancel(false)) {
            activate0();
        }
    }

    void activate0() {
        task = null;
        settlementDate = ctx.referenceService().locateSettlementDate(productId);
        if (settlementDate == null) {
            log.error("[CreateSmartOrder] Failed to get settlement-date: {}", clientOrderId);
            errorMsg = "Fail to get settlement date. ";
            state = SmartOrderState.REJECTED;
            return;
        }
        state = SmartOrderState.NEW;
        ensureEnd();
    }

    /**
     * Report this smart order after configured delay.
     * <P>If this method is recalled within the delay, execution will occur only once.
     * <P>This design is mainly to avoid sending reports too frequently.
     */
    synchronized void sendReport() {
        if (reportTask != null) {
            return; // covered by a previously reserved task
        }
        reportTask = ctx.scheduler().schedule(() -> {
            synchronized (this) {
                OrderReport report = toOrderReport();
                try {
                    ctx.frondClientService().sendMsgToAccountConnects(report, account);
                } catch (RestClientException e) {
                    log.error(e.getMessage());
                } finally {
                    reportTask = null;
                }
            }
        }, REPORT_DELAY_MILLIS, TimeUnit.MILLISECONDS);
    }

    synchronized void persist() {
        if (persistTask != null) {
            return; // covered by a previously reserved task
        }
        persistTask = ctx.scheduler().schedule(() -> {
            synchronized (this) {
                try {
                    ctx.repository().save(asEntity());
                } finally {
                    persistTask = null;
                }
            }
        }, PERSIST_DELAY_MILLIS, TimeUnit.MILLISECONDS);
    }

    /**
     * Try cancel child order generated by this smart order.
     *
     * <P>This method must be called only by <B>SmartOrder-Mechanism</B>.
     */
    boolean tryCancelChildren() {
        if (children.isEmpty())
            return false;
        children.forEach(child -> {
            OrderCancelRequest req = new OrderCancelRequest();
            req.setClientOrderId(child.getClientOrderId());
            cancellingChildren++;
            // async to avoid deadlock (give up lock of this smart order when sending request)
            // sendCancelReq entails lock on order
            CompletableFuture.runAsync(() -> ctx.sendCancelReq(req));
        });
        return true;
    }

    void ensureEnd() {
        if (timeInForce == TimeInForce.QI_GOOD_TILL_TIME) {
            // end time is regarded valid without null check
            task = ctx.scheduler().schedule(this::gttCancel,
                    triggerCancelTime - System.currentTimeMillis(), TimeUnit.MILLISECONDS);
        }
    }

    synchronized void gttCancel() {
        if (terminated() || tryCancelChildren()) {
            return;
        }
        afterCancelled();
        persist();
        sendReport();
    }

    int totalTradedQty() {
        return children.stream().mapToInt(Order::getTotalTradeQuantity).sum();
    }

    int occupiedQty() {
        return children.stream().mapToInt(Order::expectedMaxQty).sum();
    }

    void addChildCancelCnt() {
        cancellingChildren++;
    }

    void acceptClientInfo(ConnectionInfo connectionInfo) {
        String acc = connectionInfo.getAccount();
        owner = acc;
        operator = acc;
        setSourceIP(connectionInfo.getSourceIP());
        setSourcePort(connectionInfo.getSourcePort());
        setSourceMac(connectionInfo.getSourceMac());
        setSourceSystemInfo(connectionInfo.getSourceSystemInfo());
    }

    SmartOrderEntity asEntity() {
        JSONObject data = allFields();
        SmartOrderEntity entity = new SmartOrderEntity();
        entity.setData(data);
        entity.setClientOrderId(clientOrderId);
        entity.setType(getType());
        entity.setSourceIP(getSourceIP());
        entity.setSourcePort(getSourcePort());
        entity.setSourceMac(getSourceMac());
        entity.setOwner(owner);
        entity.setSourceSystemInfo(getSourceSystemInfo());
        return entity;
    }

    /**
     * Return all unique fields of this specific smart order in the persistence form as a map.
     */
    abstract Map<String, Object> uniqueFields();

    boolean filled() {
        return quantity <= totalTradedQty();
    }

    // used by persistence
    private JSONObject allFields() {
        Map<String, Object> map = uniqueFields();
        map.put("parentOrder", parentOrder);
        map.put("clientOrderId", clientOrderId);
        map.put("createTime", createTime);
        map.put("operationTime", operationTime);
        map.put("operator", operator);
        map.put("missionId", missionId);
        map.put("source", source);
        map.put("text", text);
        map.put("lastModifiedTime", lastModifiedTime);
        map.put("state", state.ordinal());
        map.put("errorMsg", errorMsg);
        map.put("triggerPlacingTime", triggerPlacingTime);
        map.put("triggerCancelDate", triggerCancelDate);
        map.put("triggerCancelTime", triggerCancelTime);
        map.put("settlementDate", settlementDate);
        return new JSONObject(map);
    }

    void onFailedOrder() { // non-limiter rejection
        tryPause();
    }

    synchronized void onReport(Report report) {
    }

    void requireNoChildBeingCancelled() throws TradingException {
        int cc = cancellingChildren;
        if (cc > 0) {
            log.error("[cancel rejected] cancelling children: {}", cc);
            throw new TradingException(ErrorCode.BUSINESS_ERROR,
                    "another modification operation is being processed or there is any child being cancelled.");
        }
    }

    // support for cancellation from users
    synchronized void cancel(OrderCancelRequest req) throws TradingException {
        if (state == SmartOrderState.INACTIVE) {
            terminate(SmartOrderState.STOPPED);
            return;
        }
        requireNonTerminated();
        requireNoChildBeingCancelled();
        if (!tryCancelChildren()) {
            afterCancelled();
            persist();
            sendReport();
        }
    }

    final void afterCancelled() {
        terminate(SmartOrderState.STOPPED);
        lastModifiedTime = operationTime = System.currentTimeMillis();
    }

    void requireNonTerminated() throws TradingException {
        if (terminated())
            throw new TradingException(ErrorCode.BUSINESS_ERROR,
                    "Illegal operation on a terminated smart order. ");
    }

    void checkQtyOnModification(NewOrderSingle newOrder) throws TradingException {
        if (newOrder.getQuantity() < totalTradedQty()) {
            throw new TradingException(ErrorCode.BUSINESS_ERROR, "Invalid quantity. ");
        }
    }

    void useInputInactive(NewOrderSingle req) {
        useFields0(req);
        long now = System.currentTimeMillis();
        lastModifiedTime = now;
        operationTime = now;
        createTime = now;
    }

    private void useFields0(NewOrderSingle req) {
        this.missionId = req.getMissionOrderId();
        this.source = req.getSource();
        this.text = req.getText();
        this.productId = req.getProductId();
        this.account = req.getAccount();
        this.limitPrice = req.isLimitPrice();
        this.side = req.getSide();
        this.openClose = req.getOpenClose();
        this.hedgeFlag = req.getHedgeFlag();
        this.quantity = req.getQuantity();
        this.price = req.getPrice();
        this.clientOrderId = req.getClientOrderId();
        this.triggerCancelDate = req.getTriggerCancelDate();
        this.triggerCancelTime = req.getTriggerCancelTime();
        this.parentOrder = req.getParentOrderId();
        int tif = req.getTimeInForce();
        this.timeInForce = tif == TimeInForce.UNKNOWN ? TimeInForce.GOOD_FOR_DAY : tif;
    }

    /**
     * @param req unused by default but enable further implementation for subclasses
     */
    boolean needCancelChildWhenModify(OrderCancelReplaceRequest req, NewOrderSingle newOrder) {
        return newOrder.getQuantity() != quantity
                || !Objects.equals(newOrder.getPrice(), price)
                || TimeInForce.changed(req, this);
    }

    synchronized void modifyText(String text) {
        this.text = text;
        persist();
        sendReport();
    }

    boolean terminated() {
        return state.terminated();
    }

    boolean active() {
        return state.active();
    }

    /**
     * Returns a status combination where the higher 16 bits stand for "OrderStatus" and the
     * lower 16 bits stand for "FisStatus".
     * <p>
     * To ensure atomicity, these 2 results are calculated and returned together.
     * Note that both OrderStatus and FisStatus must be less than 1 << 16.
     */
    private int parseState() {
        int fis;
        int ttq = totalTradedQty();
        switch (state) {
            case REJECTED:
                fis = FisStatus.RJ;
                break;
            case STOPPED:
                fis = ttq == 0 ? FisStatus.C : FisStatus.CX;
                break;
            default:
                if (ttq == 0)
                    fis = FisStatus.OK;
                else if (ttq >= quantity)
                    fis = FisStatus.TX;
                else
                    fis = FisStatus.X;
        }
        return state.report() << 16 | fis;
    }

    int typeForNewOrder() {
        return limitPrice ? OrderType.ORDER_TYPE_LIMIT : OrderType.ORDER_TYPE_MARKET;
    }

    /**
     * Place an order just as the order info tells. This is a convenient call to most simple placement
     * operation.
     */
    void placeOrder() {
        int q = quantity - totalTradedQty();
        if (q < 0) {
            log.error("[placeOrder] minus quantity: {}", q);
        } else if (q > 0) {
            placeOrder(priceForChild(), q);
        }
    }

    BigDecimal priceForChild() {
        return limitPrice ? price : null;
    }

    void placeOrder(BigDecimal price, int quantity) {
        NewOrderSingle req = orderReq(price, quantity);
        sendOrderReq(req);
    }

    /**
     * Run this smart order by given operator.
     * Operator is passed into this method to guarantee atomicity for modification on the corresponding field.
     */
    synchronized String restore() throws TradingException {
        if (state != SmartOrderState.PAUSED)
            return "Calling run() on illegal state: " + state;
        // must set RUNNING first to allow further modification on state
        this.state = SmartOrderState.RUNNING;
        // OK to modify state again via tryRestore()
        tryRestore();
        if (errorMsg != null)
            return errorMsg;
        operationTime = lastModifiedTime = System.currentTimeMillis();
        persist();
        return null;
    }

    /**
     * Do some preparation before this smart order runs.
     * <li>If this method fails, depending on implementation of subclasses, this smart order might be set REJECTED.
     * <li>This method could also serve as a signal to run an INACTIVE smart order.
     */
    abstract void doArrange();

    /**
     * Coordinate with {@link #restore()} to help build restoration logic.
     *
     * @implNote when failing to restore, assign {@link #errorMsg} with a non-null value.
     */
    protected void tryRestore() {
    }

    protected void tidy() {
    }

    /**
     * Releasing unused resources this smart order occupies when state converts to terminatedState.
     * This method should and must be called once {@link #state} become <I>terminated</I>.
     *
     * <p>This method must be called with synchronization.
     */
    synchronized void terminate(SmartOrderState terminatedState) {
        state = terminatedState;
        replace = null;
        children = Collections.emptySet(); // non-null for annoying read (like computeRestQty)
        if (task != null) {
            task.cancel(false); // OK to fail
            task = null;
        }
        tidy();
    }

    synchronized void tryPause() {
        if (state == SmartOrderState.RUNNING) {
            beforePause();
            state = SmartOrderState.PAUSED;
            tryCancelChildren();
            persist();
            sendReport();
        }
    }

    /**
     * Allow subclasses to do some customized work before pausing.
     *
     * <P>Must be called under lock!
     */
    void beforePause() {
    }

    abstract int getType();

    abstract String generateSuffix();

    /**
     * Try generating a new clientOrderId for a new child order.
     */
    String newChildId() {
        for (; ; ) { // in general this loop runs only once
            String child = clientOrderId + generateSuffix();
            if (!ctx.newOrderTradeCacheMgr().isContainOrder(child))
                return child;
        }
    }

    int reportType() {
        return SmartOrderType.report(getType());
    }

    OrderReport toOrderReport() {
        OrderReport r = new OrderReport();
        r.setCreateDate(createTime);
        r.setUpdateDate(lastModifiedTime);
        r.setOperationDate(operationTime);
        r.setSource(source);
        NewOrderSingle nos = new NewOrderSingle();
        r.setSingleOrder(nos);
        nos.setOrderType(reportType());
        nos.setMissionOrderId(missionId);
        nos.setTriggerCancelDate(triggerCancelDate);
        nos.setTriggerCancelTime(triggerCancelTime);
        nos.setTriggerPlacingTime(triggerPlacingTime);
        r.setClientOrderId(clientOrderId);
        r.setOperator(operator);
        int ttq = 0;
        BigDecimal tta = BigDecimal.ZERO;
        for (Order child : children) {
            for (Trade trade : child.getTrades()) {
                if (!trade.isLegTrade()) {
                    ttq += trade.getTradeQuantity();
                    tta = tta.add(trade.getTradeAmount());
                }
            }
        }
        r.setFilledQty(ttq);
        r.setFilledAmount(tta);
        int statusAndFisStatus = parseState();
        r.setStatus(statusAndFisStatus >>> 16);
        reportUnique(r, nos);
        return r;
    }

    abstract void reportUnique(OrderReport report, NewOrderSingle nos);

    void onTrade(Order order, Collection<Trade> trades) {
        if (order.getStatus() == OrderStatus.FILLED) {
            afterAnOrderFilled(order);
        }
    }

    void childEstablished(Order child) {
        children.add(child);
    }

    /**
     * If failed during modification, this smart order might be set errorMsg and marked as STOPPED because
     * there has been any child cancelled. In this case, this smart order stops conservatively instead of
     * risking running.
     */
    void onCancelledReport(Order order) {
        if (cancellingChildren-- > 0) {
            completeInnerChildCancellation(order);
        }
    }

    /**
     * This method deals with failed cancel requests generated by this smart order.
     *
     * <P>If a cancel-rejected message results from arbitrary user cancel operation on a child order,
     * this method might do nothing. Specifically, it is possible that under concurrent requests,
     * arbitrary user cancel operation on a child order might cause unexpected incorrect computation
     * for this smart order.
     *
     * <P>Despite of reasons above, this smart order does not stop right away in such case in order to
     * allow daemon tasks in <B>TWAP</B> work properly.
     */
    synchronized void onCancelRej(String child) {
        if (cancellingChildren > 0) {
            cancellingChildren--;
            OrderCancelReplaceRequest req = this.replace;
            if (req != null) {
                this.replace = null;
                ServerMessage msg = new ServerMessage("SmartOrderReplaceFailed", MsgLevel.WARN,
                        clientOrderId + "failed to cancel children" + child);
                msg.markUniqueResponseKey(req.getClientKey());
                ctx.frondClientService().send(msg);
            }
            log.info("[onCancelRej] failed to cancel {}", child);
        } // else might be failure on TWAP daemon (nothing to do)
    }

    void afterAnOrderFilled(Order order) {
        if (!terminated() && totalTradedQty() >= quantity) {
            terminate(SmartOrderState.DONE);
        }
    }

    /**
     * @param modify unused by default but enable further implementation for subclasses
     * @implNote this hook allows subclasses to do checks on special properties before modification
     */
    void beforeModify(NewOrderSingle modify) throws TradingException {
    }

    /**
     * Set properties of special smart order type.
     *
     * @implNote Some smart order might fail during this step (like failing to fetch market), in which
     * case this method will return a non-null value and all fields remain unchanged.
     */
    abstract String setSpecialProperties(NewOrderSingle nos);

    synchronized SmartOrder beforeCleared() {
        // It must be guaranteed that this smart order no longer works.
        // For TWAPs, atomically setting state as STOPPED is much safer and more convenient
        // than cancelling the scheduledFuture directly.
        // Child orders, if any, are not cancelled here (they might be supposed to be cleared by caller).
        terminate(SmartOrderState.STOPPED); // does nothing if already stopped
        return this;
    }
}
