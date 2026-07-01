package com.example.fixchain.exchange;

import com.example.fixchain.common.fix.FixFieldCopier;
import com.example.fixchain.common.fix.FixTags;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import quickfix.Application;
import quickfix.DoNotSend;
import quickfix.FieldNotFound;
import quickfix.IncorrectDataFormat;
import quickfix.IncorrectTagValue;
import quickfix.Message;
import quickfix.MessageCracker;
import quickfix.Session;
import quickfix.SessionID;
import quickfix.SessionNotFound;
import quickfix.UnsupportedMessageType;
import quickfix.field.AvgPx;
import quickfix.field.ClOrdID;
import quickfix.field.CumQty;
import quickfix.field.ExecID;
import quickfix.field.ExecType;
import quickfix.field.LeavesQty;
import quickfix.field.OrdStatus;
import quickfix.field.OrderID;
import quickfix.field.OrderQty;
import quickfix.field.OrigClOrdID;
import quickfix.field.Side;

import java.time.Duration;

/**
 * A trivial venue simulator: it auto-acknowledges new orders, replaces and cancels. It keeps
 * the exchange {@code OrderID(37)} stable across an amend chain (looking it up via the
 * {@code OrigClOrdID}), which is the venue-side anchor described in the design.
 */
@Component
public class ExchangeFixApplication extends MessageCracker implements Application {

    private static final Logger log = LoggerFactory.getLogger(ExchangeFixApplication.class);
    private static final SessionID ROUTER = new SessionID("FIX.4.4", "EXCHANGE", "ROUTER");
    private static final Duration TTL = Duration.ofDays(2);

    private final StringRedisTemplate redis;

    public ExchangeFixApplication(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public void onMessage(quickfix.fix44.NewOrderSingle message, SessionID sessionID) throws FieldNotFound {
        String clOrdId = message.getClOrdID().getValue();
        char side = message.getSide().getValue();
        double qty = message.getOrderQty().getValue();
        String orderId = "EX-" + incr("exch:seq:oid");
        putOrderId(clOrdId, orderId);

        quickfix.fix44.ExecutionReport er = execReport(orderId, ExecType.NEW, OrdStatus.NEW, side, qty, 0d);
        er.set(new ClOrdID(clOrdId));
        // Echo the order-attribute tags from the request straight into the ExecReport.
        FixFieldCopier.copyOrderAttributes(message, er);
        copyGoid(message, er);
        send(er);
        log.info("Exchange ACK new clOrdId={} orderId={}", clOrdId, orderId);
    }

    public void onMessage(quickfix.fix44.OrderCancelReplaceRequest message, SessionID sessionID) throws FieldNotFound {
        String clOrdId = message.getClOrdID().getValue();
        String origClOrdId = message.getOrigClOrdID().getValue();
        char side = message.getSide().getValue();
        double qty = message.isSetField(OrderQty.FIELD) ? message.getOrderQty().getValue() : 0d;
        String orderId = orderIdOf(origClOrdId);
        if (orderId == null) {
            orderId = "EX-" + incr("exch:seq:oid");
        }
        putOrderId(clOrdId, orderId);

        quickfix.fix44.ExecutionReport er = execReport(orderId, ExecType.REPLACED, OrdStatus.NEW, side, qty, 0d);
        er.set(new ClOrdID(clOrdId));
        er.set(new OrigClOrdID(origClOrdId));
        FixFieldCopier.copyOrderAttributes(message, er);
        copyGoid(message, er);
        send(er);
        log.info("Exchange ACK replace clOrdId={} orig={} orderId={}", clOrdId, origClOrdId, orderId);
    }

    public void onMessage(quickfix.fix44.OrderCancelRequest message, SessionID sessionID) throws FieldNotFound {
        String clOrdId = message.getClOrdID().getValue();
        String origClOrdId = message.getOrigClOrdID().getValue();
        char side = message.getSide().getValue();
        String orderId = orderIdOf(origClOrdId);
        if (orderId == null) {
            orderId = "EX-" + incr("exch:seq:oid");
        }
        putOrderId(clOrdId, orderId);

        quickfix.fix44.ExecutionReport er = execReport(orderId, ExecType.CANCELED, OrdStatus.CANCELED, side, 0d, 0d);
        er.set(new ClOrdID(clOrdId));
        er.set(new OrigClOrdID(origClOrdId));
        FixFieldCopier.copyOrderAttributes(message, er);
        copyGoid(message, er);
        send(er);
        log.info("Exchange ACK cancel clOrdId={} orig={} orderId={}", clOrdId, origClOrdId, orderId);
    }

    private quickfix.fix44.ExecutionReport execReport(String orderId, char execType, char ordStatus,
                                                      char side, double leaves, double cum) {
        quickfix.fix44.ExecutionReport er = new quickfix.fix44.ExecutionReport();
        er.set(new OrderID(orderId));
        er.set(new ExecID("E-" + incr("exch:seq:exec")));
        er.set(new ExecType(execType));
        er.set(new OrdStatus(ordStatus));
        er.set(new Side(side));
        er.set(new LeavesQty(leaves));
        er.set(new CumQty(cum));
        er.set(new AvgPx(0d));
        return er;
    }

    private void copyGoid(Message from, Message to) {
        if (from.isSetField(FixTags.GOID)) {
            try {
                to.setString(FixTags.GOID, from.getString(FixTags.GOID));
            } catch (FieldNotFound ignored) {
                // no-op
            }
        }
    }

    private long incr(String key) {
        Long v = redis.opsForValue().increment(key);
        return v == null ? 0L : v;
    }

    private void putOrderId(String clOrdId, String orderId) {
        redis.opsForValue().set("exch:oid:" + clOrdId, orderId, TTL);
    }

    private String orderIdOf(String clOrdId) {
        return redis.opsForValue().get("exch:oid:" + clOrdId);
    }

    private void send(Message message) {
        try {
            Session.sendToTarget(message, ROUTER);
        } catch (SessionNotFound e) {
            log.error("Session not found sending to ROUTER: {}", e.getMessage());
        }
    }

    @Override
    public void onCreate(SessionID sessionId) {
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
