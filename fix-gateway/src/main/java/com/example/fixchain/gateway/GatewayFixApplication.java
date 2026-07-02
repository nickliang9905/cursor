package com.example.fixchain.gateway;

import com.example.fixchain.common.fix.FixFieldCopier;
import com.example.fixchain.common.fix.FixTags;
import com.example.fixchain.common.fix.OrdStatusMapper;
import com.example.fixchain.common.id.GoidGenerator;
import com.example.fixchain.common.idem.IdempotencyService;
import com.example.fixchain.common.lock.RedisDistributedLock;
import com.example.fixchain.common.model.Order;
import com.example.fixchain.common.model.OrderState;
import com.example.fixchain.common.store.HopMappingStore;
import com.example.fixchain.common.store.RedisOrderStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import quickfix.Application;
import quickfix.DoNotSend;
import quickfix.FieldNotFound;
import quickfix.IncorrectDataFormat;
import quickfix.IncorrectTagValue;
import quickfix.Message;
import quickfix.MessageCracker;
import quickfix.RejectLogon;
import quickfix.Session;
import quickfix.SessionID;
import quickfix.SessionNotFound;
import quickfix.UnsupportedMessageType;
import quickfix.field.AvgPx;
import quickfix.field.ClOrdID;
import quickfix.field.CumQty;
import quickfix.field.CxlRejReason;
import quickfix.field.CxlRejResponseTo;
import quickfix.field.ExecID;
import quickfix.field.ExecType;
import quickfix.field.LeavesQty;
import quickfix.field.OrdStatus;
import quickfix.field.OrdType;
import quickfix.field.OrderID;
import quickfix.field.OrderQty;
import quickfix.field.OrigClOrdID;
import quickfix.field.Price;
import quickfix.field.Side;
import quickfix.field.Symbol;
import quickfix.field.Text;
import quickfix.field.TransactTime;

import java.time.Duration;
import java.time.LocalDateTime;

/**
 * Gateway = the chain entry point. It is the ONLY service that owns the authoritative order
 * aggregate ({@link RedisOrderStore}); every downstream service just relays FIX while carrying
 * the GOID. Responsibilities:
 *
 * <ul>
 *   <li>Assign a GOID on the first NewOrderSingle and dedup replays.</li>
 *   <li>Translate client-side ClOrdID chains to its own downstream ClOrdID chain.</li>
 *   <li>Serialize amend/cancel per GOID and advance the ClOrdID chain only on acceptance.</li>
 *   <li>Route execution reports / cancel rejects back to the client, rewriting identifiers.</li>
 * </ul>
 */
@Component
public class GatewayFixApplication extends MessageCracker implements Application {

    private static final Logger log = LoggerFactory.getLogger(GatewayFixApplication.class);

    private static final Duration IDEM_TTL = Duration.ofDays(1);
    private static final Duration LOCK_LEASE = Duration.ofSeconds(5);
    private static final Duration LOCK_WAIT = Duration.ofSeconds(5);

    private final GoidGenerator goidGenerator;
    private final RedisOrderStore orderStore;
    private final HopMappingStore hop;
    private final IdempotencyService idempotency;
    private final RedisDistributedLock lock;

    public GatewayFixApplication(GoidGenerator goidGenerator,
                                 RedisOrderStore orderStore,
                                 HopMappingStore gatewayHopMappingStore,
                                 IdempotencyService idempotency,
                                 RedisDistributedLock lock) {
        this.goidGenerator = goidGenerator;
        this.orderStore = orderStore;
        this.hop = gatewayHopMappingStore;
        this.idempotency = idempotency;
        this.lock = lock;
    }

    // ----------------------------------------------------------------- inbound: client -> chain

    public void onMessage(quickfix.fix44.NewOrderSingle message, SessionID sessionID)
            throws FieldNotFound, UnsupportedMessageType, IncorrectTagValue {
        String clientClOrdId = message.getClOrdID().getValue();
        String clientComp = sessionID.getTargetCompID();

        if (!idempotency.firstTime(clientComp + ":" + clientClOrdId, "new", IDEM_TTL)) {
            log.warn("Duplicate NewOrderSingle ignored, clOrdId={}", clientClOrdId);
            return;
        }

        String goid = goidGenerator.next();
        Order order = new Order();
        order.setGoid(goid);
        order.setClientCompId(clientComp);
        order.setClientClOrdId(clientClOrdId);
        order.setCurrentClientClOrdId(clientClOrdId);
        order.setSymbol(message.getSymbol().getValue());
        order.setSide(message.getSide().getValue());
        order.setOrdType(message.getOrdType().getValue());
        double qty = message.getOrderQty().getValue();
        order.setOrderQty(qty);
        order.setLeavesQty(qty);
        order.setCumQty(0);
        if (message.isSetPrice()) {
            order.setPrice(message.getPrice().getValue());
        }
        // Stash the common 35=D order-attribute tags on the authoritative record so we can rebuild
        // a complete 35=8 later, regardless of what any downstream hop echoes back.
        order.setCommonFields(FixFieldCopier.extractCommonFields(message));
        order.setState(OrderState.PENDING_NEW);
        if (!orderStore.createIfAbsent(order)) {
            log.warn("Order already exists for goid={}, skipping", goid);
            return;
        }

        String downClOrdId = nextDownClOrdId(goid);
        order.setDownstreamClOrdId(downClOrdId);
        orderStore.saveWithVersionBump(order);

        hop.mapDownToGoid(downClOrdId, goid);
        hop.mapDownToUp(downClOrdId, clientClOrdId);
        hop.setCurrentDown(goid, downClOrdId);
        hop.mapUpToGoid(clientClOrdId, goid);

        quickfix.fix44.NewOrderSingle out = new quickfix.fix44.NewOrderSingle();
        out.set(new ClOrdID(downClOrdId));
        out.set(new Side(order.getSide()));
        out.set(new TransactTime(LocalDateTime.now()));
        out.set(new OrdType(order.getOrdType()));
        out.set(new Symbol(order.getSymbol()));
        out.set(new OrderQty(order.getOrderQty()));
        if (message.isSetPrice()) {
            out.set(new Price(order.getPrice()));
        }
        // Carry the common attributes (Account/Currency/TimeInForce/HandlInst/...) plus any party
        // group downstream, so the whole chain sees the same 35=D fields.
        FixFieldCopier.copyOrderAttributes(message, out);
        out.setString(FixTags.GOID, goid);
        send(out, GatewaySessions.ROUTER);
        log.info("NewOrder client={} clOrdId={} -> goid={} down={}", clientComp, clientClOrdId, goid, downClOrdId);
    }

    public void onMessage(quickfix.fix44.OrderCancelReplaceRequest message, SessionID sessionID)
            throws FieldNotFound {
        final String clientNew = message.getClOrdID().getValue();
        final String clientOrig = message.getOrigClOrdID().getValue();
        final String clientComp = sessionID.getTargetCompID();

        if (!idempotency.firstTime(clientComp + ":" + clientNew, "replace", IDEM_TTL)) {
            log.warn("Duplicate CancelReplace ignored, clOrdId={}", clientNew);
            return;
        }

        final String goid = hop.goidOfUp(clientOrig);
        if (goid == null) {
            sendCancelRejectToClient(clientNew, clientOrig, "NONE", OrdStatus.REJECTED,
                    CxlRejResponseTo.ORDER_CANCEL_REPLACE_REQUEST, "Unknown OrigClOrdID", null);
            return;
        }

        final boolean hasQty = message.isSetField(OrderQty.FIELD);
        final double newQty = hasQty ? message.getOrderQty().getValue() : 0d;
        final boolean hasPrice = message.isSetField(Price.FIELD);
        final double newPrice = hasPrice ? message.getPrice().getValue() : 0d;

        lock.runLocked(goid, LOCK_LEASE, LOCK_WAIT, () -> {
            Order order = orderStore.get(goid);
            if (order == null || order.getState().isTerminal()) {
                sendCancelRejectToClient(clientNew, clientOrig,
                        order != null ? order.getExchangeOrderId() : "NONE",
                        order != null ? OrdStatusMapper.toOrdStatus(order.getState()) : OrdStatus.REJECTED,
                        CxlRejResponseTo.ORDER_CANCEL_REPLACE_REQUEST, "Order not amendable", goid);
                return null;
            }
            if (order.getState().isPending()) {
                // In-flight request outstanding: serialize by rejecting the new one (strategy 1).
                sendCancelRejectToClient(clientNew, clientOrig, order.getExchangeOrderId(),
                        OrdStatusMapper.toOrdStatus(order.getState()),
                        CxlRejResponseTo.ORDER_CANCEL_REPLACE_REQUEST, "Amend already in progress", goid);
                return null;
            }

            String downNew = nextDownClOrdId(goid);
            String downOrig = order.getDownstreamClOrdId();

            order.setPendingClientClOrdId(clientNew);
            order.setPendingDownstreamClOrdId(downNew);
            order.setState(OrderState.PENDING_REPLACE);
            orderStore.saveWithVersionBump(order);

            hop.mapDownToGoid(downNew, goid);
            hop.mapDownToUp(downNew, clientNew);
            hop.mapUpToGoid(clientNew, goid);

            quickfix.fix44.OrderCancelReplaceRequest out = new quickfix.fix44.OrderCancelReplaceRequest();
            out.set(new OrigClOrdID(downOrig));
            out.set(new ClOrdID(downNew));
            out.set(new Side(order.getSide()));
            out.set(new TransactTime(LocalDateTime.now()));
            out.set(new OrdType(order.getOrdType()));
            out.set(new Symbol(order.getSymbol()));
            if (hasQty) {
                out.set(new OrderQty(newQty));
            }
            if (hasPrice) {
                out.set(new Price(newPrice));
            }
            FixFieldCopier.copyOrderAttributes(message, out);
            out.setString(FixTags.GOID, goid);
            send(out, GatewaySessions.ROUTER);
            log.info("Replace goid={} client {}->{} down {}->{}", goid, clientOrig, clientNew, downOrig, downNew);
            return null;
        });
    }

    public void onMessage(quickfix.fix44.OrderCancelRequest message, SessionID sessionID)
            throws FieldNotFound {
        final String clientNew = message.getClOrdID().getValue();
        final String clientOrig = message.getOrigClOrdID().getValue();
        final String clientComp = sessionID.getTargetCompID();

        if (!idempotency.firstTime(clientComp + ":" + clientNew, "cancel", IDEM_TTL)) {
            log.warn("Duplicate Cancel ignored, clOrdId={}", clientNew);
            return;
        }

        final String goid = hop.goidOfUp(clientOrig);
        if (goid == null) {
            sendCancelRejectToClient(clientNew, clientOrig, "NONE", OrdStatus.REJECTED,
                    CxlRejResponseTo.ORDER_CANCEL_REQUEST, "Unknown OrigClOrdID", null);
            return;
        }

        lock.runLocked(goid, LOCK_LEASE, LOCK_WAIT, () -> {
            Order order = orderStore.get(goid);
            if (order == null || order.getState().isTerminal()) {
                sendCancelRejectToClient(clientNew, clientOrig,
                        order != null ? order.getExchangeOrderId() : "NONE",
                        order != null ? OrdStatusMapper.toOrdStatus(order.getState()) : OrdStatus.REJECTED,
                        CxlRejResponseTo.ORDER_CANCEL_REQUEST, "Order not cancelable", goid);
                return null;
            }
            if (order.getState().isPending()) {
                sendCancelRejectToClient(clientNew, clientOrig, order.getExchangeOrderId(),
                        OrdStatusMapper.toOrdStatus(order.getState()),
                        CxlRejResponseTo.ORDER_CANCEL_REQUEST, "Request already in progress", goid);
                return null;
            }

            String downNew = nextDownClOrdId(goid);
            String downOrig = order.getDownstreamClOrdId();

            order.setPendingClientClOrdId(clientNew);
            order.setPendingDownstreamClOrdId(downNew);
            order.setState(OrderState.PENDING_CANCEL);
            orderStore.saveWithVersionBump(order);

            hop.mapDownToGoid(downNew, goid);
            hop.mapDownToUp(downNew, clientNew);
            hop.mapUpToGoid(clientNew, goid);

            quickfix.fix44.OrderCancelRequest out = new quickfix.fix44.OrderCancelRequest();
            out.set(new OrigClOrdID(downOrig));
            out.set(new ClOrdID(downNew));
            out.set(new Side(order.getSide()));
            out.set(new Symbol(order.getSymbol()));
            out.set(new TransactTime(LocalDateTime.now()));
            out.set(new OrderQty(order.getOrderQty()));
            FixFieldCopier.copyOrderAttributes(message, out);
            out.setString(FixTags.GOID, goid);
            send(out, GatewaySessions.ROUTER);
            log.info("Cancel goid={} client {}->{} down {}->{}", goid, clientOrig, clientNew, downOrig, downNew);
            return null;
        });
    }

    // ----------------------------------------------------------------- inbound: router -> chain

    public void onMessage(quickfix.fix44.ExecutionReport message, SessionID sessionID)
            throws FieldNotFound {
        final String downClOrdId = message.getClOrdID().getValue();
        final String goid = resolveGoid(downClOrdId, message);
        if (goid == null) {
            log.warn("ExecReport with unresolvable clOrdId={}, dropping", downClOrdId);
            return;
        }

        final String execId = message.getExecID().getValue();
        final char execType = message.getExecType().getValue();
        final char ordStatus = message.getOrdStatus().getValue();
        final String exchOrderId = message.isSetField(OrderID.FIELD) ? message.getOrderID().getValue() : null;
        final Double cumQty = message.isSetField(CumQty.FIELD) ? message.getCumQty().getValue() : null;
        final Double leavesQty = message.isSetField(LeavesQty.FIELD) ? message.getLeavesQty().getValue() : null;
        final Double avgPx = message.isSetField(AvgPx.FIELD) ? message.getAvgPx().getValue() : null;
        final Double reportOrderQty = message.isSetField(OrderQty.FIELD) ? message.getOrderQty().getValue() : null;
        final Double reportPrice = message.isSetField(Price.FIELD) ? message.getPrice().getValue() : null;
        final java.util.Map<String, String> reportCommon = FixFieldCopier.extractCommonFields(message);

        lock.runLocked(goid, LOCK_LEASE, LOCK_WAIT, () -> {
            Order order = orderStore.get(goid);
            if (order == null) {
                return null;
            }
            if (execId.equals(order.getLastExecId())) {
                return null; // duplicate execution report
            }

            if (exchOrderId != null) {
                order.setExchangeOrderId(exchOrderId);
            }
            if (cumQty != null) {
                order.setCumQty(cumQty);
            }
            if (leavesQty != null) {
                order.setLeavesQty(leavesQty);
            }
            if (avgPx != null) {
                order.setAvgPx(avgPx);
            }
            // Keep the authoritative order in sync with an accepted replace (new qty/price).
            if (reportOrderQty != null) {
                order.setOrderQty(reportOrderQty);
            }
            if (reportPrice != null) {
                order.setPrice(reportPrice);
            }
            // Refresh the stored common attributes with anything the venue echoed (report-driven,
            // same idea as qty/price above), so an accepted amend keeps the record complete.
            if (!reportCommon.isEmpty()) {
                order.getCommonFields().putAll(reportCommon);
            }
            order.setLastExecId(execId);

            String clientOrig = order.getCurrentClientClOrdId();
            boolean accepted = execType == ExecType.REPLACED || execType == ExecType.CANCELED;
            if (accepted && order.getPendingDownstreamClOrdId() != null) {
                order.setDownstreamClOrdId(order.getPendingDownstreamClOrdId());
                hop.setCurrentDown(goid, order.getDownstreamClOrdId());
                order.setPendingDownstreamClOrdId(null);
            }
            if (accepted && order.getPendingClientClOrdId() != null) {
                order.setCurrentClientClOrdId(order.getPendingClientClOrdId());
                order.setPendingClientClOrdId(null);
            }
            order.setState(OrdStatusMapper.fromOrdStatus(ordStatus));
            orderStore.saveWithVersionBump(order);

            String upClOrdId = hop.upOfDown(downClOrdId);
            if (upClOrdId == null) {
                upClOrdId = order.getCurrentClientClOrdId();
            }

            quickfix.fix44.ExecutionReport back = new quickfix.fix44.ExecutionReport();
            back.set(new OrderID(order.getExchangeOrderId() != null ? order.getExchangeOrderId() : "NONE"));
            back.set(new ExecID(execId));
            back.set(new ExecType(execType));
            back.set(new OrdStatus(ordStatus));
            back.set(new Side(order.getSide()));
            back.set(new LeavesQty(order.getLeavesQty()));
            back.set(new CumQty(order.getCumQty()));
            back.set(new AvgPx(order.getAvgPx()));
            back.set(new ClOrdID(upClOrdId));
            // Replay the common 35=D attributes from the authoritative record first; the typed
            // fields below then override qty/price/etc with the current authoritative values.
            FixFieldCopier.applyCommonFields(order.getCommonFields(), back);
            FixFieldCopier.copyPartyIds(message, back);
            back.set(new Symbol(order.getSymbol()));
            // Enrich order-attribute tags from the single authoritative order record, so the
            // client always gets a complete ExecReport regardless of what downstream echoed.
            back.set(new OrderQty(order.getOrderQty()));
            back.set(new OrdType(order.getOrdType()));
            if (order.getPrice() > 0) {
                back.set(new Price(order.getPrice()));
            }
            if (execType == ExecType.REPLACED || execType == ExecType.CANCELED
                    || execType == ExecType.PENDING_REPLACE || execType == ExecType.PENDING_CANCEL) {
                back.set(new OrigClOrdID(clientOrig));
            }
            back.setString(FixTags.GOID, goid);
            send(back, GatewaySessions.CLIENT);
            return null;
        });
    }

    public void onMessage(quickfix.fix44.OrderCancelReject message, SessionID sessionID)
            throws FieldNotFound {
        final String downClOrdId = message.getClOrdID().getValue();
        final String goid = resolveGoid(downClOrdId, message);
        if (goid == null) {
            log.warn("CancelReject with unresolvable clOrdId={}, dropping", downClOrdId);
            return;
        }
        final char responseTo = message.isSetField(CxlRejResponseTo.FIELD)
                ? message.getCxlRejResponseTo().getValue()
                : CxlRejResponseTo.ORDER_CANCEL_REQUEST;
        final String text = message.isSetField(Text.FIELD) ? message.getText().getValue() : "Rejected";
        final boolean hasStatus = message.isSetField(OrdStatus.FIELD);
        final char msgStatus = hasStatus ? message.getOrdStatus().getValue() : OrdStatus.NEW;

        lock.runLocked(goid, LOCK_LEASE, LOCK_WAIT, () -> {
            Order order = orderStore.get(goid);
            if (order == null) {
                return null;
            }
            // Roll back to the real state reported by the venue; the request was NOT accepted,
            // so the ClOrdID chain is not advanced.
            char realStatus = hasStatus
                    ? msgStatus
                    : OrdStatusMapper.toOrdStatus(rollbackState(order.getState()));
            String upClOrdId = order.getPendingClientClOrdId() != null
                    ? order.getPendingClientClOrdId()
                    : order.getCurrentClientClOrdId();

            order.setPendingClientClOrdId(null);
            order.setPendingDownstreamClOrdId(null);
            order.setState(OrdStatusMapper.fromOrdStatus(realStatus));
            orderStore.saveWithVersionBump(order);

            sendCancelRejectToClient(upClOrdId, order.getCurrentClientClOrdId(),
                    order.getExchangeOrderId() != null ? order.getExchangeOrderId() : "NONE",
                    realStatus, responseTo, text, goid);
            return null;
        });
    }

    // ----------------------------------------------------------------- helpers

    private String resolveGoid(String downClOrdId, Message message) {
        String goid = hop.goidOfDown(downClOrdId);
        if (goid == null && message.isSetField(FixTags.GOID)) {
            try {
                goid = message.getString(FixTags.GOID);
            } catch (FieldNotFound ignored) {
                goid = null;
            }
        }
        return goid;
    }

    private OrderState rollbackState(OrderState pending) {
        if (pending == OrderState.PENDING_CANCEL || pending == OrderState.PENDING_REPLACE) {
            return OrderState.NEW;
        }
        return pending;
    }

    private String nextDownClOrdId(String goid) {
        return "GW-" + goid + "-" + hop.nextDownSeq(goid);
    }

    private void sendCancelRejectToClient(String clOrdId, String origClOrdId, String orderId,
                                          char ordStatus, char responseTo, String text, String goid) {
        quickfix.fix44.OrderCancelReject reject = new quickfix.fix44.OrderCancelReject();
        reject.set(new OrderID(orderId != null ? orderId : "NONE"));
        reject.set(new ClOrdID(clOrdId));
        reject.set(new OrigClOrdID(origClOrdId));
        reject.set(new OrdStatus(ordStatus));
        reject.set(new CxlRejResponseTo(responseTo));
        reject.set(new CxlRejReason(CxlRejReason.OTHER));
        reject.set(new Text(text));
        if (goid != null) {
            reject.setString(FixTags.GOID, goid);
        }
        send(reject, GatewaySessions.CLIENT);
    }

    private void send(Message message, SessionID sessionID) {
        try {
            Session.sendToTarget(message, sessionID);
        } catch (SessionNotFound e) {
            log.error("Session not found while sending to {}: {}", sessionID, e.getMessage());
        }
    }

    // ----------------------------------------------------------------- QuickFIX/J Application

    @Override
    public void onCreate(SessionID sessionId) {
        log.info("Session created: {}", sessionId);
    }

    @Override
    public void onLogon(SessionID sessionId) {
        log.info("Logon: {}", sessionId);
    }

    @Override
    public void onLogout(SessionID sessionId) {
        log.info("Logout: {}", sessionId);
    }

    @Override
    public void toAdmin(Message message, SessionID sessionId) {
    }

    @Override
    public void fromAdmin(Message message, SessionID sessionId) {
    }

    @Override
    public void toApp(Message message, SessionID sessionId) throws DoNotSend {
    }

    @Override
    public void fromApp(Message message, SessionID sessionId)
            throws FieldNotFound, IncorrectDataFormat, IncorrectTagValue, UnsupportedMessageType {
        crack(message, sessionId);
    }
}
