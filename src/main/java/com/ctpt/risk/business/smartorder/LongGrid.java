package com.ctpt.risk.business.smartorder;

import com.ctpt.risk.bean.qi.Market;
import com.ctpt.risk.bean.qi.consts.OpenClose;
import com.ctpt.risk.bean.qi.consts.OrderSide;
import com.ctpt.risk.business.smartorder.constant.SmartOrderType;
import com.ctpt.risk.error.ErrorCode;
import com.ctpt.risk.support.BusinessEx;
import com.ctpt.risk.support.CommonUtil;
import com.ctpt.risk.support.UUIDUtil;
import com.ctpt.risk.trading.bo.Order;
import com.ctpt.risk.trading.exceptions.TradingException;
import com.ctpt.risk.trading.protocol.protocolclass.order.NewOrderSingle;
import com.ctpt.risk.trading.protocol.protocolclass.order.OrderReport;
import com.ctpt.risk.trading.protocol.protocolclass.order.basebo.QIGrid2;
import qit.protobuf.reference.common.TickSizeOuterClass;

import javax.annotation.Nullable;
import java.math.BigDecimal;
import java.util.Map;

import static com.ctpt.risk.business.smartorder.GridMath.ceiling;
import static com.ctpt.risk.business.smartorder.GridMath.floor;
import static com.ctpt.risk.business.smartorder.GridMath.higher;
import static com.ctpt.risk.business.smartorder.GridMath.lower;
import static com.ctpt.risk.business.smartorder.GridMath.trim2greater;
import static com.ctpt.risk.business.smartorder.GridMath.trim2smaller;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.F_BUY_PRICE_SHIFT;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.F_MAX_NET_POS;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.F_NET_POS;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.F_PROFIT_RATIO;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.F_SELL_PRICE_SHIFT;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.F_STEP;

public class LongGrid extends AbstractGrid { // (Grid2)

    /**
     * A buy or sell line where the last triggered order happened.
     */
    BigDecimal cross = null;

    /**
     * {@code true} if last order is of sell side, or otherwise {@code false}.
     * <p>
     * This field is valid only when {@link #cross} is non-null.
     */
    boolean goingUp;

    // dummy heads
    LGNode buyTraces = new LGNode(); // an increasing linked list
    LGNode sellTraces = new LGNode(); // a decreasing linked list

    // user-provided fields

    int initialPos; // this field might present different from what user provided after modified
    Integer maxNetPos;
    BigDecimal step;
    BigDecimal profitRatio;
    Integer buyPriceShift;
    Integer sellPriceShift;

    LongGrid(SmartOrderContext ctx) {
        super(ctx);
    }

    LongGrid(SmartOrderContext ctx, NewOrderSingle nos) {
        super(ctx, nos);
        QIGrid2 grid2 = nos.getQiGrid2();
        this.buyPriceStrategy = grid2.getBuyPriceStrategy();
        this.sellPriceStrategy = grid2.getSellPriceStrategy();
        this.buyQuantity = grid2.getBuyQuantity();
        this.sellQuantity = grid2.getSellQuantity();
        this.ceiling = grid2.getCeiling();
        this.floor = grid2.getFloor();
        this.baseLine = grid2.getBaseLine();
        this.initialPos = grid2.getNetPos() - realPos(); // backtrack onto initialPos
        this.maxNetPos = grid2.getMaxNetPos();
        this.step = grid2.getStep();
        this.profitRatio = grid2.getProfitRatio();
        this.buyPriceShift = grid2.getBuyPriceShift();
        this.sellPriceShift = grid2.getSellPriceShift();
    }

    int minPos() { // initPos + buyPos - sellMax
        int p = initialPos;
        for (Order o : children) {
            if (o.getSide() == OrderSide.BUY) {
                p += o.getTotalTradeQuantity();
            } else {
                p -= o.expectedMaxQty();
            }
        }
        return p;
    }

    int maxPos() { // initPos + buyMax - sellPos
        int p = initialPos;
        for (Order o : children) {
            if (o.getSide() == OrderSide.BUY) {
                p += o.expectedMaxQty();
            } else {
                p -= o.getTotalTradeQuantity();
            }
        }
        return p;
    }

    /**
     * Current real position. (Any rest quantity of hanging orders is ignored)
     */
    int realPos() {
        int p = 0;
        for (Order o : children) {
            if (o.getSide() == OrderSide.BUY) {
                p += o.getTotalTradeQuantity();
            } else {
                p -= o.getTotalTradeQuantity();
            }
        }
        return p;
    }

    boolean overPos(int n) {
        return maxNetPos != null && n >= maxNetPos;
    }

    BigDecimal withLowestSellLine(BigDecimal x, BigDecimal profit) {
        return floor == null ? x : trim2greater(floor.add(profit), x);
    }

    BigDecimal withHighestBuyLine(BigDecimal x, BigDecimal profit) {
        return ceiling == null ? x : trim2smaller(ceiling.subtract(profit), x);
    }

    BigDecimal floorExclusive(BigDecimal x, BigDecimal base, BigDecimal exclusive) {
        return x.equals(exclusive) ? lower(x, base, step) : floor(x, base, step);
    }

    BigDecimal ceilingExclusive(BigDecimal x, BigDecimal base, BigDecimal exclusive) {
        return x.equals(exclusive) ? higher(x, base, step) : ceiling(x, base, step);
    }

    void watchUp(BigDecimal p0, BigDecimal p, Market market) {
        BigDecimal stp = this.step;
        BigDecimal profit = stp.multiply(profitRatio);
        // calculate intersection [p0, p] ∩ [floor + profit, ceiling]
        BigDecimal lo = withLowestSellLine(p0, profit);
        BigDecimal hi = trim2smaller(ceiling, p);
        int minPos = minPos();
        if (minPos <= 0) {
            return;
        }
        if (cross == null) {
            BigDecimal base = baseLine.add(profit);
            hi = floor(hi, base, stp);
            lo = ceilingExclusive(lo, base, p0);
            if (hi.compareTo(lo) < 0) {
                return;
            }
        } else {
            lo = cross.add(goingUp ? stp : profit);
            if (hi.compareTo(lo) < 0) {
                return;
            }
            // move down onto the sell line
            hi = hi.subtract(hi.subtract(lo).remainder(stp));
        }
        LGNode node = retrieveSell(hi);
        if (node.hasHangingOrder()) {
            // blocked by a hanging order
            return;
        }
        node.order = sell0(hi.subtract(lo).divideToIntegralValue(stp).intValue() + 1, minPos, market, hi);
    }

    LGNode retrieveSell(BigDecimal sellLine) {
        LGNode head = sellTraces;
        for (LGNode cur; (cur = head.next) != null; ) {
            int dir = sellLine.compareTo(cur.priceLevel);
            if (dir < 0) {
                // continue
                head = cur;
            } else {
                // release tail and help GC
                cur.next = null;
                if (dir == 0) {
                    return cur;
                }
                // end search
                break;
            }
        }
        return head.link(sellLine);
    }

    void watchDown(BigDecimal p0, BigDecimal p, Market market) {
        BigDecimal stp = this.step;
        BigDecimal profit = stp.multiply(profitRatio);
        // calculate intersection [p, p0] ∩ [floor, ceiling - profit]
        BigDecimal lo = trim2greater(floor, p);
        BigDecimal hi = withHighestBuyLine(p0, profit);
        int maxPos = maxPos();
        if (overPos(maxPos)) {
            return;
        }
        if (cross == null) {
            BigDecimal base = baseLine;
            lo = ceiling(lo, base, stp);
            hi = floorExclusive(hi, base, p0);
            if (hi.compareTo(lo) < 0) {
                return;
            }
        } else {
            hi = cross.subtract(goingUp ? profit : stp);
            if (hi.compareTo(lo) < 0) {
                return;
            }
            // move up onto the buy line
            lo = lo.add(hi.subtract(lo).remainder(stp));
        }
        LGNode node = retrieveBuy(lo);
        if (node.hasHangingOrder()) {
            // blocked by a hanging order
            return;
        }
        node.order = buy0(hi.subtract(lo).divideToIntegralValue(stp).intValue() + 1, maxPos, market, lo);
    }

    LGNode retrieveBuy(BigDecimal buyLine) {
        LGNode head = buyTraces;
        for (LGNode cur; (cur = head.next) != null; ) {
            int dir = buyLine.compareTo(cur.priceLevel);
            if (dir > 0) {
                // continue
                head = cur;
            } else {
                // release tail and help GC
                cur.next = null;
                if (dir == 0) {
                    return cur;
                }
                // end search
                break;
            }
        }
        return head.link(buyLine);
    }

    @Nullable
    Order buy0(int n, int maxPos, Market market, BigDecimal lo) {
        Order o = null;
        BigDecimal price = computePrice(market, lo, true); // variable reused as price
        if (price == null) {
            logNullPrice();
        } else {
            price = tryShift(price, buyPriceShift);
            n *= buyQuantity; // variable reused as qty
            if (maxNetPos != null) {
                n = Math.min(n, maxNetPos - maxPos);
            }
            NewOrderSingle req = orderReq(price, n);
            req.setOpenClose(CommonUtil.isCTPContract(productId) ? OpenClose.AUTO : OpenClose.UNKNOWN);
            req.setSide(OrderSide.BUY);
            sendOrderReq(req);
            o = ctx.newOrderTradeCacheMgr().getOrderByClientOrderId(req.getClientOrderId());
            cross = lo;
            goingUp = false;
        }
        return o;
    }

    @Nullable
    Order sell0(int n, int minPos, Market market, BigDecimal hi) {
        Order o = null;
        BigDecimal price = computePrice(market, hi, false); // variable reused as price
        if (price == null) {
            logNullPrice();
        } else {
            price = tryShift(price, sellPriceShift);
            n *= sellQuantity; // variable reused as qty
            n = Math.min(n, minPos);
            NewOrderSingle req = orderReq(price, n);
            req.setOpenClose(CommonUtil.isCTPContract(productId) ? OpenClose.AUTO : OpenClose.UNKNOWN);
            req.setSide(OrderSide.SELL);
            sendOrderReq(req);
            o = ctx.newOrderTradeCacheMgr().getOrderByClientOrderId(req.getClientOrderId());
            cross = hi;
            goingUp = true;
        }
        return o;
    }

    BigDecimal tryShift(BigDecimal p, Integer shift) {
        if (shift != null && shift != 0) {
            TickSizeOuterClass.TickSize tickSize = ctx.referenceService().locateTickSize(productId, p);
            if (tickSize != null && tickSize.hasTick()) {
                BigDecimal tick = CommonUtil.toBigDecimal(tickSize.getTick());
                return p.add(tick.multiply(new BigDecimal(shift)));
            } // else do not shift
        }
        return p;
    }

    @Override
    void checkAndPrepare() throws BusinessEx {
        if (missionId != null) {
            throw new BusinessEx("Grid order cannot be attached to a mission");
        }
        check0(floor, baseLine, ceiling, step, profitRatio);
    }

    void check0(BigDecimal f, BigDecimal bl, BigDecimal c, BigDecimal s, BigDecimal p) throws TradingException {
        if (bl == null) {
            throw new TradingException(ErrorCode.BUSINESS_ERROR, "Base line is required");
        } else if (c != null && f != null && c.compareTo(f) <= 0) {
            throw new TradingException(ErrorCode.BUSINESS_ERROR, "Ceiling must be greater than floor");
        } else if (s == null || s.signum() <= 0) {
            throw new TradingException(ErrorCode.BUSINESS_ERROR, "Step must be positive");
        } else if (p == null || p.signum() <= 0) {
            throw new TradingException(ErrorCode.BUSINESS_ERROR, "Profit ratio must be positive");
        }
    }

    @Override
    Map<String, Object> uniqueFields() {
        Map<String, Object> map = getCommonGridFields();
        map.put(F_MAX_NET_POS, maxNetPos);
        map.put(F_STEP, step);
        map.put(F_PROFIT_RATIO, profitRatio);
        map.put(F_BUY_PRICE_SHIFT, buyPriceShift);
        map.put(F_SELL_PRICE_SHIFT, sellPriceShift);
        map.put(F_NET_POS, initialPos);
        return map;
    }

    @Override
    int getType() {
        return SmartOrderType.LONG_GRID;
    }

    @Override
    String generateSuffix() {
        return "#LG_" + UUIDUtil.generate(6);
    }

    @Override
    void beforeModify(NewOrderSingle nos) throws TradingException {
        checkLifecycleInvariant(nos);
        QIGrid2 grid2 = nos.getQiGrid2();
        check0(grid2.getFloor(), grid2.getBaseLine(), grid2.getCeiling(), grid2.getStep(), grid2.getProfitRatio());
    }

    @Override
    void reportUnique(OrderReport report, NewOrderSingle nos) {
        QIGrid2 data = new QIGrid2();
        data.setBaseLine(baseLine);
        data.setBuyPriceStrategy(buyPriceStrategy);
        data.setSellPriceStrategy(sellPriceStrategy);
        data.setBuyQuantity(buyQuantity);
        data.setSellQuantity(sellQuantity);
        data.setCeiling(ceiling);
        data.setFloor(floor);
        data.setMaxNetPos(maxNetPos);
        data.setStep(step);
        data.setProfitRatio(profitRatio);
        data.setBuyPriceShift(buyPriceShift);
        data.setSellPriceShift(sellPriceShift);
        nos.setQiGrid2(data);
        report.setNetPos(initialPos + realPos()); // different from uniqueFields() !!!
    }

    @Override
    String setSpecialProperties(NewOrderSingle nos) {
        QIGrid2 data = nos.getQiGrid2();
        this.buyPriceStrategy = data.getBuyPriceStrategy();
        this.sellPriceStrategy = data.getSellPriceStrategy();
        this.buyQuantity = data.getBuyQuantity();
        this.sellQuantity = data.getSellQuantity();
        this.ceiling = data.getCeiling();
        this.floor = data.getFloor();
        this.baseLine = data.getBaseLine();
        this.initialPos = data.getNetPos() - realPos(); // backtrack onto initialPos
        this.maxNetPos = data.getMaxNetPos();
        this.step = data.getStep();
        this.profitRatio = data.getProfitRatio();
        this.buyPriceShift = data.getBuyPriceShift();
        this.sellPriceShift = data.getSellPriceShift();
        return null;
    }
}
