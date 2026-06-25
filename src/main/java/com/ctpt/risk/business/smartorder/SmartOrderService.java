package com.ctpt.risk.business.smartorder;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.ctpt.risk.bean.PreOperation;
import com.ctpt.risk.bean.qi.*;
import com.ctpt.risk.bean.qi.consts.*;
import com.ctpt.risk.bean.restful.InitSequence;
import com.ctpt.risk.business.market.MarketDataCacheService;
import com.ctpt.risk.business.position.PositionService;
import com.ctpt.risk.business.reference.ReferenceService;
import com.ctpt.risk.business.reference.notice.InnerExchangeSettleEvent;
import com.ctpt.risk.business.reference.notice.InnerNoticeEvent;
import com.ctpt.risk.business.reference.notice.ProductExpiredEvent;
import com.ctpt.risk.business.settlement.cleardata.ClearDateReportService;
import com.ctpt.risk.business.smartorder.constant.SmartOrderState;
import com.ctpt.risk.business.smartorder.constant.SmartOrderType;
import com.ctpt.risk.business.smartorder.entity.SmartOrderEntity;
import com.ctpt.risk.business.smartorder.vo.TimePlan;
import com.ctpt.risk.error.ErrorCode;
import com.ctpt.risk.nest.service.ConnectionMgrService;
import com.ctpt.risk.nest.service.FrondClientService;
import com.ctpt.risk.support.CommonUtil;
import com.ctpt.risk.task.mongo.SmartOrderRepository;
import com.ctpt.risk.trading.bo.Order;
import com.ctpt.risk.trading.bo.OrderEvent;
import com.ctpt.risk.trading.exceptions.TradingException;
import com.ctpt.risk.trading.intf.OrderEventListener;
import com.ctpt.risk.trading.intf.TradingExecutor;
import com.ctpt.risk.trading.protocol.protocolclass.enums.OrderType;
import com.ctpt.risk.trading.protocol.protocolclass.order.NewOrderMulti;
import com.ctpt.risk.trading.protocol.protocolclass.order.NewOrderSingle;
import com.ctpt.risk.trading.protocol.protocolclass.order.OrderCancelReplaceRequest;
import com.ctpt.risk.trading.protocol.protocolclass.order.OrderCancelRequest;
import com.ctpt.risk.trading.protocol.protocolclass.order.OrderReport;
import com.ctpt.risk.trading.protocol.protocolclass.order.ServerMessage;
import com.ctpt.risk.trading.service.NewOrderTradeCacheMgr;
import com.ctpt.risk.trading.tradingexecutor.SimpleOrderExecutor;
import com.ctpt.risk.trading.tradingexecutor.TradingExecType;
import com.google.common.io.CharStreams;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import qit.protobuf.trading.order.NewOrderSingleOuterClass;

import javax.annotation.Nonnull;
import javax.annotation.Resource;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static com.ctpt.risk.business.smartorder.SmartOrderConstants.*;
import static com.ctpt.risk.business.smartorder.TWAP.adaptPartitionStyle;
import static com.ctpt.risk.business.smartorder.TWAP.adaptTradingStyle;

/**
 * Orchestrates the lifecycle of smart orders.
 *
 * <p>The individual smart-order behaviours now live in their own top-level
 * classes (see {@link SmartOrder} and its subclasses). This service wires them
 * together and supplies their collaborators by implementing
 * {@link SmartOrderContext}.
 */
@Service
@Slf4j
public class SmartOrderService implements PreOperation, TradingExecutor, OrderEventListener, SmartOrderContext {

    private static final String EXCHANGE_MARKET_ORDER_CONFIG = "market-order-config.json";

    @Override
    public InitSequence preOrder() {
        return InitSequence.SMART_ORDER;
    }

    /**
     * Cache for all smart orders keyed by {@code clientOrderId}.
     *
     * <P>This cache is declared ConcurrentHashMap instead of Map or ConcurrentMap
     * to support effective parallel operation APIs in {@link ConcurrentHashMap}.
     *
     * <P><B>Whenever you want to manage and monitor smart orders, use this cache
     * instead of {@link #watchers}, which is <I>unreliable</I>.</B>
     */
    private ConcurrentHashMap<String, SmartOrder> smartOrders;

    /**
     * Cache for market watchers grouped by productId in MarketMonitors.
     *
     * <P>This cache holds the <B>global concurrency control</B> across caching market watchers
     * and receiving concerned messages. We must prevent any message from <B>coming in between
     * the beginning and the end of an watcher construction</B>.
     *
     * <P>This cache should never be used as a manager for smart orders, because it can hold
     * "decayed" nodes which might have already been stopped. These nodes will be cleared once
     * a corresponding market message comes. Moreover, as the market messages are supposed to
     * come frequently enough, which means "decayed nodes" may be cleared quickly and automatically,
     * we do not clean the "decayed" nodes manually. Anyhow, if you need to monitor all smart orders
     * and manage them, please use {@link #smartOrders} instead.
     */
    private final Map<String, MarketMonitor> watchers = new ConcurrentHashMap<>();

    private final ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(3);

    private Set<String> marketOrderSupport;

    @Resource
    MarketDataCacheService marketService;
    @Resource
    private FrondClientService frondClientService;
    @Resource
    private ReferenceService referenceService;
    @Resource
    SmartOrderRepository repository;
    @Resource
    NewOrderTradeCacheMgr newOrderTradeCacheMgr;
    @Resource
    ConnectionMgrService connectionMgrService;
    @Resource
    private ClearDateReportService clearDateReportService;
    @Resource
    PositionService positionSvc;
    @Resource
    SimpleOrderExecutor simpleOrderExecutor;

    // ------------------------------------------------------------------
    // SmartOrderContext implementation
    // ------------------------------------------------------------------

    @Override
    public ScheduledThreadPoolExecutor scheduler() {
        return scheduler;
    }

    @Override
    public ReferenceService referenceService() {
        return referenceService;
    }

    @Override
    public FrondClientService frondClientService() {
        return frondClientService;
    }

    @Override
    public SmartOrderRepository repository() {
        return repository;
    }

    @Override
    public NewOrderTradeCacheMgr newOrderTradeCacheMgr() {
        return newOrderTradeCacheMgr;
    }

    @Override
    public SimpleOrderExecutor simpleOrderExecutor() {
        return simpleOrderExecutor;
    }

    @Override
    public PositionService positionService() {
        return positionSvc;
    }

    @Override
    public Market getMarket(String productId) {
        return marketService.syncToGetMarket(productId);
    }

    @Override
    public void register(MarketWatcher watcher) {
        watchers.computeIfAbsent(watcher.productId, k -> new MarketMonitor())
                .add(watcher);
    }

    @Override
    public void sendCancelReq(OrderCancelRequest req) {
//            clientMsgService.orderCancelRequest(req); todo 需要适配新的撤单接口
    }

    @Override
    public void sendReplaceReq(OrderCancelReplaceRequest req) {
//            clientMsgService.orderCancelReplaceRequest(req); todo 需要适配新的改单接口
    }

    @Override
    public void onTimePlan(TimePlan timePlan) {
        try {
            frondClientService.sendMsgToTradingAccAllConnects(timePlan, timePlan.getAccount());
        } catch (RestClientException e) {
            log.error(e.getMessage());
        }
    }

    @Override
    public boolean marketOrderSupported(String exchange) {
        return marketOrderSupport != null && marketOrderSupport.contains(exchange);
    }

    // ------------------------------------------------------------------
    // Smart order orchestration
    // ------------------------------------------------------------------

    void requireNonCustomContract(String contract) throws TradingException {
        if (referenceService.isCustomContract(contract)) {
            throw new TradingException(ErrorCode.BUSINESS_ERROR,
                    "There is no support for custom spread contracts under smart orders");
        }
    }

    private SmartOrder makeOrder(NewOrderSingle req) {
        int type = req.getOrderType();
        switch (type) {
            case OrderType.ORDER_TYPE_QI_STOP:
                return new StopOrder(this, req);
            case SmartOrderType.MARKET_IF_TOUCHED_ORDER:
                return new MarketIfTouchedOrder(this, req);
            case SmartOrderType.MOVE_STOP_ORDER:
                return new MoveStopOrder(this, req);
            case SmartOrderType.ICEBERG:
                return new Iceberg(this, req);
            case SmartOrderType.ONE_CANCEL_THE_OTHER_ORDER:
                return new OneCancelTheOtherOrder(this, req);
            case SmartOrderType.TWAP:
                return new TWAP(this, req);
            case SmartOrderType.LOOP:
                return new Loop(this, req);
            case SmartOrderType.GRID:
                return new Grid(this, req);
            case SmartOrderType.LONG_GRID:
                return new LongGrid(this, req);
            default:
                throw new IllegalArgumentException("Unsupported smart order type: " + type);
        }
    }

    @Override
    public void placeSingleOrder(NewOrderSingle req) {
        String id = req.getClientOrderId();
        SmartOrder so = makeOrder(req);
        smartOrders.put(id, so);
        String clientKey = req.getClientKey();
        ServerMessage msg;
        try {
            Long tpt = so.triggerPlacingTime;
            if (tpt == null) {
                so.activate0();
            } else {
                // ensure start
                so.task = scheduler.schedule(so::activate0,
                        tpt - System.currentTimeMillis(), TimeUnit.MILLISECONDS);
            }
            ConnectionInfo connect = connectionMgrService.requireConnect(clientKey);
            String contract = req.getProductId();
            requireNonCustomContract(contract);
            requireNonExist(id);
            marketService.subMarket(contract);
            so.acceptClientInfo(connect);
            if (so.active())
                so.doArrange();
            msg = new ServerMessage("CreateSmartOrder", MsgLevel.INFO, id + "success");
        } catch (TradingException e) {
            msg = new ServerMessage("CreateSmartOrder", MsgLevel.ERROR, id + "failed");
        }
        so.persist();
        so.sendReport(); // report must be sent even if on failure
        msg.markUniqueResponseKey(clientKey);
        frondClientService.send(msg);
    }

    /**
     * Inform cached market watchers with given market info,
     * which is expected to be the newest.
     */
    public void onMarketInfo(Market market) {
        MarketMonitor monitor = watchers.get(market.getProductId());
        if (monitor != null) {
            monitor.accept(market);
        }
    }

    /**
     * Data clear instruction for single exchange.
     *
     * @param data <p>
     *             {
     *             "exchangeCode": "CME",
     *             "settlementDate": "2024-05-27"
     *             }
     *             </P>
     */
    public void onExchangeDataClear(InnerExchangeSettleEvent data) {
        String exchangeCode = data.getExchangeCode();
        String settlementDate = data.getSettlementDate();
        int sd = CommonUtil.dateString2Proto(settlementDate);
        List<String> removed = doClear(so -> {
            if (!exchangeCode.equals(CommonUtil.getExchangeCode(so.productId)))
                return false;
            int tif = so.timeInForce;
            if (tif == TimeInForce.QI_GOOD_TILL_CANCELLED || tif == TimeInForce.QI_GOOD_TILL_TIME)
                return so.terminated();
            if (tif == TimeInForce.QI_GOOD_TILL_DATE) {
                return so.terminated() || sd >= CommonUtil.dateString2Proto(so.getTriggerCancelDate());
            } else {
                String currentSettlementDate = referenceService.getSettlementDate(so.productId);
                if (currentSettlementDate == null) {
                    // 未获取到当前交易日，默认为合约过期
                    log.warn("{} [Exchange-data-clear] [Warning] Cannot get settlement date for {}", exchangeCode, so.productId);
                    return false;
                }
                return settlementDate.compareTo(so.settlementDate) >= 0 && currentSettlementDate.compareTo(so.settlementDate) >= 0;
            }
        });
        log.info("[{} {}] [Exchange-data-clear] smartOrders {} destroyed", exchangeCode, settlementDate, removed);
    }

    @Override
    public void onOrderEvent(OrderEvent event) {
        Order order = event.getOrder();
        String parentOrderId = order.getParentOrderId();
        SmartOrder so;
        if (parentOrderId == null || (so = smartOrders.get(parentOrderId)) == null)
            return;
        so.onOrderEvent(order, event.getTrades(), event.getType());
    }

    /**
     * 永久清理
     */
    public void clearSmartOrderByAccountIn(Set<String> accounts) {
        doClear(smartOrder -> accounts.contains(smartOrder.account));
    }

    /**
     * Clear smart orders using given predicate.
     *
     * @return clientOrderIds of cleared smart orders
     */
    final List<String> doClear(Predicate<SmartOrder> predicate) {
        List<SmartOrder> smartOrderList = smartOrders.values()
                .stream()// expected to be faster than parallelStream
                .filter(predicate)
                .map(SmartOrder::beforeCleared)
                .collect(Collectors.toList());
        List<String> toBeRemoved = smartOrderList.stream()
                .map(so -> so.clientOrderId)
                .collect(Collectors.toList());
        toBeRemoved.forEach(smartOrders::remove);
        repository.deleteAllById(toBeRemoved);
        // 发送清理消息
        sendSmartOrderClearMsg(smartOrderList);
        return toBeRemoved;
    }

    @EventListener
    public void onTradingPhase(InnerNoticeEvent innerNoticeEvent) {
        if (innerNoticeEvent instanceof ProductExpiredEvent) {
            if (smartOrders == null) {
                return;
            }
            Set<String> productIds = ((ProductExpiredEvent) innerNoticeEvent).getProducts();
            smartOrders.values()
                    .stream()
                    .filter(so -> productIds.contains(so.productId))
                    .forEach(so -> {
                        so.terminate(SmartOrderState.STOPPED);
                        so.sendReport();
                    });
        }
    }

    private void sendSmartOrderClearMsg(List<SmartOrder> smartOrders) {
        for (SmartOrder smartOrder : smartOrders) {
            clearDateReportService.sendSmartClearReportMsg(Collections.singleton(smartOrder.account), smartOrder.clientOrderId);
        }
    }

    void requireNonExist(String id) throws TradingException {
        SmartOrder smartOrder = smartOrders.get(id);
        if (smartOrder != null) {
            log.error("[Fatal error] duplicate clientOrderId: {}", id);
            throw new TradingException(ErrorCode.BUSINESS_ERROR, "duplicate clientOrderId");
        }
    }

    /**
     * Create a smart order using given data.
     *
     * <P><B>About thread safety:</B>
     * <P>Distinct from other user operations, some parts, like running, persistence and caching,
     * are not organized by explicit synchronization, because they are equivalently guaranteed by
     * checking clientOrderId. All clientOrderIds from caller are regarded trusted though,
     * we log error on a "small" effort without synchronization in case anyhow.
     */
    void create(NewOrderSingle req) throws TradingException {
        String clientOrderId = req.getClientOrderId();

    }

    SmartOrder requireSmartOrder(String clientOrderId) throws TradingException {
        SmartOrder smartOrder = smartOrders.get(clientOrderId);
        if (smartOrder == null) {
            throw new TradingException(ErrorCode.BUSINESS_ERROR, SMART_ORDER_ABSENT + clientOrderId);
        }
        return smartOrder;
    }

    public void modifyText(OrderCommentRequest req) {
        String clientOrderId = req.getOrderId();
        SmartOrder smartOrder = smartOrders.get(clientOrderId);
        if (smartOrder != null) {
            smartOrder.modifyText(req.getComment());
        } // else ignored
    }

    public void init() {
        // avoid garbage retention of cancelled tasks,
        // if the retention is acceptable, remove the line below
        scheduler.setRemoveOnCancelPolicy(true);
        // load market order support information
        loadExchangeMarketOrderConfig();
        // load data from database
        ConcurrentHashMap<String, SmartOrder> map = repository.findAll().stream().filter(SmartOrderEntity::valid).collect(Collectors.toMap(
                SmartOrderEntity::getClientOrderId,
                this::deserialize,
                (o1, o2) -> {
                    throw new IllegalStateException(String.format("Duplicate key %s", o1.clientOrderId));
                },
                ConcurrentHashMap::new));
        this.smartOrders = map;
        // finally register GTT mechanism
        map.forEach((key, smartOrder) -> {
            Long tct = smartOrder.triggerCancelTime;
            if (tct != null && !smartOrder.terminated()) {
                smartOrder.task = scheduler.schedule(
                        smartOrder::gttCancel, tct - System.currentTimeMillis(), TimeUnit.MILLISECONDS);
            }
        });
    }

    private void loadExchangeMarketOrderConfig() {
        try (InputStream handle = getClass().getClassLoader().getResourceAsStream(EXCHANGE_MARKET_ORDER_CONFIG)) {
            String fileContext = CharStreams.toString(
                    new InputStreamReader(Objects.requireNonNull(handle), StandardCharsets.UTF_8));
            final List<String> array = JSON.parseArray(fileContext, String.class);
            marketOrderSupport = new HashSet<>(array);
            log.info("load exchange market-order config finished");
        } catch (Exception e) {
            log.warn("load exchange market-order config error", e);
        }
    }

    // used by deserialization
    private void setCommonFields(SmartOrder smartOrder, JSONObject data) {
        smartOrder.parentOrder = data.getString("parentOrder");
        smartOrder.clientOrderId = data.getString("clientOrderId");
        smartOrder.createTime = data.getLongValue("createTime");
        smartOrder.operationTime = data.getLongValue("operationTime");
        smartOrder.operator = data.getString("operator");
        smartOrder.missionId = data.getString("missionId");
        smartOrder.source = data.getIntValue("source");
        smartOrder.text = data.getString("text");
        smartOrder.lastModifiedTime = data.getLongValue("lastModifiedTime");
        smartOrder.errorMsg = data.getString("errorMsg");
        smartOrder.state = SmartOrderState.of(data.getIntValue("state"));
        smartOrder.triggerPlacingTime = data.getLong("triggerPlacingTime");
        smartOrder.triggerCancelTime = data.getLong("triggerCancelTime");
        smartOrder.triggerCancelDate = data.getString("triggerCancelDate");
        smartOrder.settlementDate = data.getString("settlementDate");
    }

    private void reloadMarketWatcherIfNotTriggered(MarketWatcher watcher, JSONObject data) {
        boolean triggered = data.getBooleanValue(FIELD_TRIGGERED);
        watcher.triggered = triggered;
        if (watcher.terminated() || triggered)
            return;
        register(watcher);
    }

    private SmartOrder deserialize(SmartOrderEntity entity) {
        JSONObject data = entity.getData();
        switch (entity.getType()) {
            case SmartOrderType.STOP_ORDER:
                StopOrder so = new StopOrder(this);
                setCommonFields(so, data);
                so.stopPrice = data.getBigDecimal(STOP_PRICE);
                reloadMarketWatcherIfNotTriggered(so, data);
                return so;
            case SmartOrderType.MARKET_IF_TOUCHED_ORDER:
                MarketIfTouchedOrder mit = new MarketIfTouchedOrder(this);
                setCommonFields(mit, data);
                mit.triggerPrice = data.getBigDecimal(TRIGGER_PRICE);
                mit.directionUp = data.getBooleanValue("directionUp");
                reloadMarketWatcherIfNotTriggered(mit, data);
                return mit;
            case SmartOrderType.MOVE_STOP_ORDER:
                MoveStopOrder mso = new MoveStopOrder(this);
                setCommonFields(mso, data);
                mso.moveTick = data.getIntValue(MOVE_TICK);
                mso.movePriceTick = data.getIntValue(MOVE_PRICE_TICK);
                mso.standout = data.getBigDecimal("standout");
                mso.childOrderPrice = data.getBigDecimal("childOrderPrice");
                reloadMarketWatcherIfNotTriggered(mso, data);
                return mso;
            case SmartOrderType.ICEBERG:
                Iceberg iceberg = new Iceberg(this);
                setCommonFields(iceberg, data);
                iceberg.displayQty = data.getLongValue(DISPLAY_QTY);
                iceberg.priceStrategy = NewOrderSingleOuterClass.PriceStrategyType.forNumber(data.getIntValue(PRICE_STRATEGY));
                iceberg.variance = data.getInteger(VARIANCE);
                iceberg.offset = data.getInteger(OFFSET);
                return iceberg;
            case SmartOrderType.ONE_CANCEL_THE_OTHER_ORDER:
                OneCancelTheOtherOrder oco = new OneCancelTheOtherOrder(this);
                setCommonFields(oco, data);
                oco.expectedPrice = data.getBigDecimal(EXPECTED_PRICE);
                oco.stopPrice = data.getBigDecimal(STOP_PRICE);
                reloadMarketWatcherIfNotTriggered(oco, data);
                return oco;
            case SmartOrderType.TWAP:
                TWAP twap = new TWAP(this);
                setCommonFields(twap, data);
                if (!twap.state.terminated()) {
                    twap.state = SmartOrderState.PAUSED;
                }
                twap.start = data.getLongValue(START);
                twap.end = data.getLongValue(END);
                twap.partitionStyle = adaptPartitionStyle(data.get(PARTITION_STYLE));
                twap.partitionValue = data.getIntValue(PARTITION_VALUE);
                twap.tradingStyle = adaptTradingStyle(data.get(TRADING_STYLE));
                JSONArray timetable = data.getJSONArray("timetable");
                if (timetable != null) {
                    List<Stage> list = timetable.toJavaList(Stage.class);
                    twap.executeIndex = list.size();
                    twap.timetable = list;
                }
                return twap;
            case SmartOrderType.LOOP:
                Loop loop = new Loop(this);
                setCommonFields(loop, data);
                if (!loop.state.terminated()) {
                    loop.state = SmartOrderState.PAUSED;
                }
                loop.basePrice = data.getIntValue(F_BASE_PRICE);
                loop.buyOffset = data.getIntValue(F_BUY_OFFSET);
                loop.sellOffset = data.getIntValue(F_SELL_OFFSET);
                loop.maxCycles = data.getIntValue(F_MAX_CYCLES);
                loop.remain = data.getIntValue(F_REMAIN);
                loop.frozenShare = data.getIntValue(F_FROZEN_SHARE);
                loop.frozenPrice = data.getBigDecimal(F_FROZEN_PRICE);
                return loop;
            case SmartOrderType.GRID:
                Grid grid = new Grid(this);
                setCommonFields(grid, data);
                grid.gridType = NewOrderSingleOuterClass.GridType.forNumber(data.getIntValue(F_GRID_TYPE));
                grid.buyPriceStrategy = NewOrderSingleOuterClass.PriceStrategyType.forNumber(data.getIntValue(F_BUY_PRICE_STRATEGY));
                grid.sellPriceStrategy = NewOrderSingleOuterClass.PriceStrategyType.forNumber(data.getIntValue(F_SELL_PRICE_STRATEGY));
                grid.buyQuantity = data.getIntValue(F_BUY_QTY);
                grid.sellQuantity = data.getIntValue(F_SELL_QTY);
                grid.ceiling = data.getBigDecimal(F_CEILING);
                grid.floor = data.getBigDecimal(F_FLOOR);
                grid.baseLine = data.getBigDecimal(F_BASE_LINE);
                grid.stepType = NewOrderSingleOuterClass.NumberType.forNumber(data.getIntValue(F_STEP_TYPE));
                grid.upwardStep = data.getBigDecimal(F_UPWARD_STEP);
                grid.downwardStep = data.getBigDecimal(F_DOWNWARD_STEP);
                reloadMarketWatcherIfNotTriggered(grid, data);
                return grid;
            case SmartOrderType.LONG_GRID:
                LongGrid longGrid = new LongGrid(this);
                setCommonFields(longGrid, data);
                longGrid.buyPriceStrategy = NewOrderSingleOuterClass.PriceStrategyType.forNumber(data.getIntValue(F_BUY_PRICE_STRATEGY));
                longGrid.sellPriceStrategy = NewOrderSingleOuterClass.PriceStrategyType.forNumber(data.getIntValue(F_SELL_PRICE_STRATEGY));
                longGrid.buyQuantity = data.getIntValue(F_BUY_QTY);
                longGrid.sellQuantity = data.getIntValue(F_SELL_QTY);
                longGrid.ceiling = data.getBigDecimal(F_CEILING);
                longGrid.floor = data.getBigDecimal(F_FLOOR);
                longGrid.baseLine = data.getBigDecimal(F_BASE_LINE);
                longGrid.initialPos = data.getIntValue(F_NET_POS); // field name and key are different !
                longGrid.maxNetPos = data.getInteger(F_MAX_NET_POS);
                longGrid.profitRatio = data.getBigDecimal(F_PROFIT_RATIO);
                longGrid.step = data.getBigDecimal(F_STEP);
                reloadMarketWatcherIfNotTriggered(longGrid, data);
                return longGrid;
            default:
                throw new IllegalArgumentException("bad smart order type");
        }
    }

    private SmartOrder findByChild(String child) {
        // (locate at simple iceberg in case of "#SI_X#")
        int i = child.lastIndexOf('#');
        if (i != -1) {
            String parentOrder = child.substring(0, i);
            return smartOrders.get(parentOrder);
        } else {
            return null;
        }
    }

    public void onCancelRej(String clientOrderId) {
        SmartOrder smartOrder = findByChild(clientOrderId);
        if (smartOrder != null) {
            smartOrder.onCancelRej(clientOrderId);
        } // else simply ignores
    }

    public boolean hasOrder(String clientOrderId) {
        return smartOrders.containsKey(clientOrderId);
    }

    public void syncSmartOrders(String sessionId, String clientKey, Set<String> accounts, long seqNum) {
        smartOrders.forEachValue(Long.MAX_VALUE, so -> {
            if (accounts.contains(so.account) && so.seqNum > seqNum) {
                OrderReport report = so.toOrderReport();
                report.setClientKey(clientKey);
                report.setSessionId(sessionId);
                report.setResponseKeys(Collections.singletonList(clientKey));
                frondClientService.sendToSession(sessionId, report);
            }
        });
    }

    @Override
    public TradingExecType getType() {
        return TradingExecType.SMART;
    }

    @Override
    public void placeMultiOrder(NewOrderMulti orderReq) throws TradingException {

    }

    @Override
    public void cancelOrder(OrderCancelRequest req) throws TradingException {
        SmartOrder smartOrder = requireSmartOrder(req.getClientOrderId());
        smartOrder.cancel(req);
    }

    @Override
    public void activateOrder(String id) throws TradingException {
        SmartOrder order = requireSmartOrder(id);
        order.forcedActivate();
    }

    @Override
    public void runOrder(String clientOrderId) throws TradingException {
        SmartOrder so = requireSmartOrder(clientOrderId);
        so.restore();
        so.sendReport();
    }

    @Override
    public void modifyOrder(OrderCancelReplaceRequest req) throws TradingException {
        SmartOrder so = requireSmartOrder(req.getClientOrderId());
        so.modify(req);
    }

    @Override
    public void pauseOrder(String clientOrderId) throws TradingException {
        SmartOrder so = requireSmartOrder(clientOrderId);
        so.tryPause();
    }

    public void checkOrderShouldExpire(Map<String, Integer> config) {
        if (smartOrders != null) {
            long nowInSeconds = System.currentTimeMillis() / 1000;
            smartOrders.forEachValue(Long.MAX_VALUE, so -> so.checkExpire(nowInSeconds, config));
        }
    }

    public void tryLink(@Nonnull String parentId, Order child) {
        SmartOrder parent = smartOrders.get(parentId);
        if (parent != null) {
            parent.load(child);
        }
    }
}
