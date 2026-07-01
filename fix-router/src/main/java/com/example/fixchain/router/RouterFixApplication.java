package com.example.fixchain.router;

import com.example.fixchain.common.fix.FixTags;
import com.example.fixchain.common.store.HopMappingStore;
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
import quickfix.Session;
import quickfix.SessionID;
import quickfix.SessionNotFound;
import quickfix.UnsupportedMessageType;
import quickfix.field.ClOrdID;
import quickfix.field.ExecType;
import quickfix.field.OrigClOrdID;

/**
 * Router = a middle hop. It does NOT own the order aggregate (that single copy lives in the
 * gateway's Redis store). It only carries the GOID through and maintains its OWN per-hop
 * ClOrdID chain, proving the rule: every hop rewrites {@code ClOrdID(11)}/{@code OrigClOrdID(41)}
 * with its own values and never copies them verbatim across sessions.
 */
@Component
public class RouterFixApplication extends MessageCracker implements Application {

    private static final Logger log = LoggerFactory.getLogger(RouterFixApplication.class);

    private final HopMappingStore hop;

    public RouterFixApplication(HopMappingStore routerHopMappingStore) {
        this.hop = routerHopMappingStore;
    }

    // ----------------------------------------------------------------- gateway -> exchange

    public void onMessage(quickfix.fix44.NewOrderSingle message, SessionID sessionID) throws FieldNotFound {
        String goid = requireGoid(message);
        if (goid == null) {
            return;
        }
        String upClOrdId = message.getClOrdID().getValue();
        String downClOrdId = mintDown(goid);
        hop.mapDownToGoid(downClOrdId, goid);
        hop.mapDownToUp(downClOrdId, upClOrdId);
        hop.setCurrentDown(goid, downClOrdId);

        message.set(new ClOrdID(downClOrdId));
        message.setString(FixTags.GOID, goid);
        send(message, RouterSessions.EXCHANGE);
        log.info("Relay NewOrder goid={} up={} -> down={}", goid, upClOrdId, downClOrdId);
    }

    public void onMessage(quickfix.fix44.OrderCancelReplaceRequest message, SessionID sessionID) throws FieldNotFound {
        String goid = requireGoid(message);
        if (goid == null) {
            return;
        }
        relayAmend(message, goid, message.getClOrdID().getValue());
    }

    public void onMessage(quickfix.fix44.OrderCancelRequest message, SessionID sessionID) throws FieldNotFound {
        String goid = requireGoid(message);
        if (goid == null) {
            return;
        }
        relayAmend(message, goid, message.getClOrdID().getValue());
    }

    private void relayAmend(Message message, String goid, String upClOrdId) {
        String downNew = mintDown(goid);
        String downOrig = hop.currentDown(goid);
        hop.mapDownToGoid(downNew, goid);
        hop.mapDownToUp(downNew, upClOrdId);

        message.setField(new ClOrdID(downNew));
        if (downOrig != null) {
            message.setField(new OrigClOrdID(downOrig));
        }
        message.setString(FixTags.GOID, goid);
        send(message, RouterSessions.EXCHANGE);
        log.info("Relay amend/cancel goid={} up={} down {}->{}", goid, upClOrdId, downOrig, downNew);
    }

    // ----------------------------------------------------------------- exchange -> gateway

    public void onMessage(quickfix.fix44.ExecutionReport message, SessionID sessionID) throws FieldNotFound {
        String downClOrdId = message.getClOrdID().getValue();
        String goid = hop.goidOfDown(downClOrdId);
        if (goid == null && message.isSetField(FixTags.GOID)) {
            goid = message.getString(FixTags.GOID);
        }
        String upClOrdId = hop.upOfDown(downClOrdId);
        char execType = message.getExecType().getValue();
        if (goid != null && (execType == ExecType.NEW || execType == ExecType.REPLACED)) {
            hop.setCurrentDown(goid, downClOrdId);
        }
        if (upClOrdId != null) {
            message.setField(new ClOrdID(upClOrdId));
        }
        if (goid != null) {
            message.setString(FixTags.GOID, goid);
        }
        send(message, RouterSessions.GATEWAY);
    }

    public void onMessage(quickfix.fix44.OrderCancelReject message, SessionID sessionID) throws FieldNotFound {
        String downClOrdId = message.getClOrdID().getValue();
        String goid = hop.goidOfDown(downClOrdId);
        if (goid == null && message.isSetField(FixTags.GOID)) {
            goid = message.getString(FixTags.GOID);
        }
        String upClOrdId = hop.upOfDown(downClOrdId);
        if (upClOrdId != null) {
            message.setField(new ClOrdID(upClOrdId));
        }
        if (goid != null) {
            message.setString(FixTags.GOID, goid);
        }
        send(message, RouterSessions.GATEWAY);
    }

    // ----------------------------------------------------------------- helpers

    private String requireGoid(Message message) throws FieldNotFound {
        if (message.isSetField(FixTags.GOID)) {
            return message.getString(FixTags.GOID);
        }
        log.warn("Inbound message without GOID tag, dropping");
        return null;
    }

    private String mintDown(String goid) {
        return "RT-" + goid + "-" + hop.nextDownSeq(goid);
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
