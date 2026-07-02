package com.example.fixchain.common.model;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The single authoritative order aggregate. Exactly ONE copy of this exists in Redis,
 * keyed by {@link #goid} (the Global Order ID). Every service in the FIX chain reads and
 * writes this same record instead of keeping its own private copy of the order.
 *
 * <p>The per-hop, session-scoped {@code ClOrdID} values are intentionally NOT the identity
 * of the order; they live in {@code HopMappingStore}. The stable identity across the whole
 * chain and the whole amend/cancel lifecycle is {@link #goid}.</p>
 */
public class Order {

    /** Global Order ID - the stable anchor across every service and every amend/cancel. */
    private String goid;

    /** Exchange assigned OrderID (FIX tag 37); stable across an amend chain. */
    private String exchangeOrderId;

    // ----- client (entry) side identifiers -----
    private String clientCompId;
    /** The very first ClOrdID the client sent. */
    private String clientClOrdId;
    /** The ClOrdID the client considers "current" (advances on each accepted replace/cancel). */
    private String currentClientClOrdId;
    /** The ClOrdID of the client's in-flight replace/cancel request, if any. */
    private String pendingClientClOrdId;

    // ----- downstream (next hop) side identifiers -----
    /** The ClOrdID currently accepted by the downstream hop (used as OrigClOrdID on amend). */
    private String downstreamClOrdId;
    /** The downstream ClOrdID of an in-flight replace/cancel we sent, if any. */
    private String pendingDownstreamClOrdId;

    // ----- economic terms & execution state -----
    private String symbol;
    private char side;
    private char ordType;
    private double price;
    private double orderQty;
    private double cumQty;
    private double leavesQty;
    private double avgPx;

    /**
     * The "common" order-attribute tags echoed from the original NewOrderSingle(35=D) that are
     * NOT already carried as typed columns above (e.g. Account/Currency/TimeInForce/HandlInst/
     * SecurityID...). Stored as tag(as string) -> raw string value so any FIX field round-trips
     * losslessly, and so the authoritative record alone can rebuild a complete ExecutionReport
     * (35=8) without depending on whether a downstream hop echoed them back.
     */
    private Map<String, String> commonFields = new LinkedHashMap<>();

    private OrderState state;
    /** Optimistic-lock version; bumped on every persisted mutation. */
    private long version;
    /** Last applied ExecID, used to drop out-of-order / duplicate execution reports. */
    private String lastExecId;
    private String rejectText;

    private long createdAt;
    private long updatedAt;

    public String getGoid() { return goid; }
    public void setGoid(String goid) { this.goid = goid; }

    public String getExchangeOrderId() { return exchangeOrderId; }
    public void setExchangeOrderId(String exchangeOrderId) { this.exchangeOrderId = exchangeOrderId; }

    public String getClientCompId() { return clientCompId; }
    public void setClientCompId(String clientCompId) { this.clientCompId = clientCompId; }

    public String getClientClOrdId() { return clientClOrdId; }
    public void setClientClOrdId(String clientClOrdId) { this.clientClOrdId = clientClOrdId; }

    public String getCurrentClientClOrdId() { return currentClientClOrdId; }
    public void setCurrentClientClOrdId(String currentClientClOrdId) { this.currentClientClOrdId = currentClientClOrdId; }

    public String getPendingClientClOrdId() { return pendingClientClOrdId; }
    public void setPendingClientClOrdId(String pendingClientClOrdId) { this.pendingClientClOrdId = pendingClientClOrdId; }

    public String getDownstreamClOrdId() { return downstreamClOrdId; }
    public void setDownstreamClOrdId(String downstreamClOrdId) { this.downstreamClOrdId = downstreamClOrdId; }

    public String getPendingDownstreamClOrdId() { return pendingDownstreamClOrdId; }
    public void setPendingDownstreamClOrdId(String pendingDownstreamClOrdId) { this.pendingDownstreamClOrdId = pendingDownstreamClOrdId; }

    public String getSymbol() { return symbol; }
    public void setSymbol(String symbol) { this.symbol = symbol; }

    public char getSide() { return side; }
    public void setSide(char side) { this.side = side; }

    public char getOrdType() { return ordType; }
    public void setOrdType(char ordType) { this.ordType = ordType; }

    public double getPrice() { return price; }
    public void setPrice(double price) { this.price = price; }

    public double getOrderQty() { return orderQty; }
    public void setOrderQty(double orderQty) { this.orderQty = orderQty; }

    public double getCumQty() { return cumQty; }
    public void setCumQty(double cumQty) { this.cumQty = cumQty; }

    public double getLeavesQty() { return leavesQty; }
    public void setLeavesQty(double leavesQty) { this.leavesQty = leavesQty; }

    public double getAvgPx() { return avgPx; }
    public void setAvgPx(double avgPx) { this.avgPx = avgPx; }

    public Map<String, String> getCommonFields() { return commonFields; }
    public void setCommonFields(Map<String, String> commonFields) {
        this.commonFields = commonFields == null ? new LinkedHashMap<>() : commonFields;
    }

    public OrderState getState() { return state; }
    public void setState(OrderState state) { this.state = state; }

    public long getVersion() { return version; }
    public void setVersion(long version) { this.version = version; }

    public String getLastExecId() { return lastExecId; }
    public void setLastExecId(String lastExecId) { this.lastExecId = lastExecId; }

    public String getRejectText() { return rejectText; }
    public void setRejectText(String rejectText) { this.rejectText = rejectText; }

    public long getCreatedAt() { return createdAt; }
    public void setCreatedAt(long createdAt) { this.createdAt = createdAt; }

    public long getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(long updatedAt) { this.updatedAt = updatedAt; }
}
