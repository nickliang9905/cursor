package com.example.fixchain.client;

import com.example.fixchain.common.fix.FixTags;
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
import quickfix.field.Account;
import quickfix.field.ClOrdID;
import quickfix.field.Currency;
import quickfix.field.HandlInst;
import quickfix.field.OrdStatus;
import quickfix.field.OrdType;
import quickfix.field.OrderQty;
import quickfix.field.OrigClOrdID;
import quickfix.field.Price;
import quickfix.field.Side;
import quickfix.field.Symbol;
import quickfix.field.Text;
import quickfix.field.TimeInForce;
import quickfix.field.TransactTime;

import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicBoolean;

/** Drives one order through its whole life: NEW -> REPLACE -> CANCEL, and prints every reply. */
@Component
public class ClientFixApplication extends MessageCracker implements Application {

    private static final Logger log = LoggerFactory.getLogger(ClientFixApplication.class);
    private static final SessionID GATEWAY = new SessionID("FIX.4.4", "CLIENT", "GATEWAY");

    private final AtomicBoolean scriptStarted = new AtomicBoolean(false);

    public void onMessage(quickfix.fix44.ExecutionReport er, SessionID sessionID) throws FieldNotFound {
        String goid = er.isSetField(FixTags.GOID) ? er.getString(FixTags.GOID) : "-";
        String symbol = er.isSetField(quickfix.field.Symbol.FIELD) ? er.getString(quickfix.field.Symbol.FIELD) : "-";
        String ordType = er.isSetField(OrdType.FIELD) ? er.getString(OrdType.FIELD) : "-";
        String orderQty = er.isSetField(OrderQty.FIELD) ? er.getString(OrderQty.FIELD) : "-";
        String px = er.isSetField(Price.FIELD) ? er.getString(Price.FIELD) : "-";
        String account = er.isSetField(Account.FIELD) ? er.getString(Account.FIELD) : "-";
        String tif = er.isSetField(TimeInForce.FIELD) ? er.getString(TimeInForce.FIELD) : "-";
        String ccy = er.isSetField(Currency.FIELD) ? er.getString(Currency.FIELD) : "-";
        log.info("<== ExecReport clOrdId={} orderId={} execType={} ordStatus={} symbol={} ordType={} orderQty={} price={} account={} tif={} ccy={} leaves={} cum={} GOID={}",
                er.getClOrdID().getValue(),
                er.getOrderID().getValue(),
                er.getExecType().getValue(),
                er.getOrdStatus().getValue(),
                symbol, ordType, orderQty, px, account, tif, ccy,
                er.getLeavesQty().getValue(),
                er.getCumQty().getValue(),
                goid);
    }

    public void onMessage(quickfix.fix44.OrderCancelReject reject, SessionID sessionID) throws FieldNotFound {
        String goid = reject.isSetField(FixTags.GOID) ? reject.getString(FixTags.GOID) : "-";
        String text = reject.isSetField(Text.FIELD) ? reject.getText().getValue() : "";
        log.info("<== CancelReject clOrdId={} orig={} ordStatus={} text='{}' GOID={}",
                reject.getClOrdID().getValue(),
                reject.getOrigClOrdID().getValue(),
                reject.getOrdStatus().getValue(),
                text,
                goid);
    }

    @Override
    public void onLogon(SessionID sessionId) {
        log.info("Logon: {} - starting scripted order flow", sessionId);
        if (scriptStarted.compareAndSet(false, true)) {
            Thread t = new Thread(this::runScript, "client-script");
            t.setDaemon(true);
            t.start();
        }
    }

    private void runScript() {
        try {
            String suffix = Long.toString(System.currentTimeMillis());
            String c1 = "C1-" + suffix;
            String c2 = "C2-" + suffix;
            String c3 = "C3-" + suffix;

            Thread.sleep(1500);
            log.info("==> NewOrderSingle clOrdId={} BUY 100 AAPL @ 10.00 acct=ACC1 tif=0 ccy=USD", c1);
            quickfix.fix44.NewOrderSingle nos = new quickfix.fix44.NewOrderSingle();
            nos.set(new ClOrdID(c1));
            nos.set(new Side(Side.BUY));
            nos.set(new TransactTime(LocalDateTime.now()));
            nos.set(new OrdType(OrdType.LIMIT));
            nos.set(new Symbol("AAPL"));
            nos.set(new OrderQty(100));
            nos.set(new Price(10.00));
            // "Common" 35=D attributes that must survive round-trip into the 35=8 reports.
            nos.set(new Account("ACC1"));
            nos.set(new Currency("USD"));
            nos.set(new TimeInForce(TimeInForce.DAY));
            nos.set(new HandlInst(HandlInst.AUTOMATED_EXECUTION_ORDER_PRIVATE_NO_BROKER_INTERVENTION));
            Session.sendToTarget(nos, GATEWAY);

            Thread.sleep(2000);
            log.info("==> CancelReplace clOrdId={} orig={} -> 150 @ 10.50", c2, c1);
            quickfix.fix44.OrderCancelReplaceRequest rep = new quickfix.fix44.OrderCancelReplaceRequest();
            rep.set(new OrigClOrdID(c1));
            rep.set(new ClOrdID(c2));
            rep.set(new Side(Side.BUY));
            rep.set(new TransactTime(LocalDateTime.now()));
            rep.set(new OrdType(OrdType.LIMIT));
            rep.set(new Symbol("AAPL"));
            rep.set(new OrderQty(150));
            rep.set(new Price(10.50));
            Session.sendToTarget(rep, GATEWAY);

            Thread.sleep(2000);
            log.info("==> Cancel clOrdId={} orig={}", c3, c2);
            quickfix.fix44.OrderCancelRequest can = new quickfix.fix44.OrderCancelRequest();
            can.set(new OrigClOrdID(c2));
            can.set(new ClOrdID(c3));
            can.set(new Side(Side.BUY));
            can.set(new Symbol("AAPL"));
            can.set(new TransactTime(LocalDateTime.now()));
            can.set(new OrderQty(150));
            Session.sendToTarget(can, GATEWAY);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (SessionNotFound e) {
            log.error("Cannot send: session not found: {}", e.getMessage());
        }
    }

    @Override
    public void onCreate(SessionID sessionId) {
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
