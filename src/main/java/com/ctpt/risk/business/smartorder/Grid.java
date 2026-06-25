package com.ctpt.risk.business.smartorder;

import com.ctpt.risk.bean.qi.Market;
import com.ctpt.risk.bean.qi.consts.OpenClose;
import com.ctpt.risk.bean.qi.consts.OrderSide;
import com.ctpt.risk.business.position.PositionSum;
import com.ctpt.risk.business.smartorder.constant.SmartOrderType;
import com.ctpt.risk.error.ErrorCode;
import com.ctpt.risk.support.BusinessEx;
import com.ctpt.risk.support.CommonUtil;
import com.ctpt.risk.support.UUIDUtil;
import com.ctpt.risk.trading.exceptions.TradingException;
import com.ctpt.risk.trading.protocol.protocolclass.order.NewOrderSingle;
import com.ctpt.risk.trading.protocol.protocolclass.order.OrderReport;
import com.ctpt.risk.trading.protocol.protocolclass.order.basebo.QIGrid;
import qit.protobuf.trading.order.NewOrderSingleOuterClass;

import java.math.BigDecimal;
import java.util.Map;

import static com.ctpt.risk.business.smartorder.GridMath.trim2greater;
import static com.ctpt.risk.business.smartorder.GridMath.trim2smaller;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.F_DOWNWARD_STEP;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.F_GRID_TYPE;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.F_STEP_TYPE;
import static com.ctpt.risk.business.smartorder.SmartOrderConstants.F_UPWARD_STEP;

public class Grid extends AbstractGrid {

    static final int GRID_TYPE_NEUTRAL = 0;
    static final int GRID_TYPE_LONG = 1;
    static final int GRID_TYPE_SHORT = 2;

    // user-provided fields

    NewOrderSingleOuterClass.GridType gridType;
    NewOrderSingleOuterClass.NumberType stepType;
    BigDecimal upwardStep;
    BigDecimal downwardStep;

    Grid(SmartOrderContext ctx) {
        super(ctx);
    }

    Grid(SmartOrderContext ctx, NewOrderSingle nos) {
        super(ctx, nos);
        QIGrid grid = nos.getQiGrid();
        this.buyPriceStrategy = grid.getBuyPriceStrategy();
        this.sellPriceStrategy = grid.getSellPriceStrategy();
        this.buyQuantity = grid.getBuyQuantity();
        this.sellQuantity = grid.getSellQuantity();
        this.ceiling = grid.getCeiling();
        this.floor = grid.getFloor();
        this.baseLine = grid.getBaseLine();
        this.gridType = grid.getGridType();
        this.stepType = grid.getStepType();
        this.upwardStep = grid.getUpwardStep();
        this.downwardStep = grid.getDownwardStep();
    }

    @Override
    String setSpecialProperties(NewOrderSingle nos) {
        return null;
    }

    /**
     * Place order for this grid.
     *
     * @param csl cross line being triggered
     * @param oc  openClose
     */
    void placeOrder0(BigDecimal csl, int oc, int qty, int side, Market market) {
        BigDecimal price = computePrice(market, csl, side == OrderSide.BUY);
        if (price == null) {
            logNullPrice();
            return;
        }
        NewOrderSingle req = orderReq(price, qty);
        req.setOpenClose(oc);
        req.setSide(side);
        sendOrderReq(req);
        // replace baseLine with crossLine
        this.baseLine = csl;
    }

    void watchUp(BigDecimal p0, BigDecimal p, Market market) {
        // calculate intersection [p0, p] ∩ [floor, ceiling]
        BigDecimal lo = trim2greater(floor, p0);
        BigDecimal hi = trim2smaller(ceiling, p);
        if (lo.compareTo(hi) > 0) {
            return;
        }
        BigDecimal exactUpwardStep = stepType == NewOrderSingleOuterClass.NumberType.NUMBER_TYPE_EXACT_VALUE
                ? upwardStep
                : percentBaseLine(upwardStep);
        BigDecimal r = hi.subtract(baseLine).remainder(exactUpwardStep);
        if (r.signum() < 0) {
            r = r.add(exactUpwardStep); // shift complement
        }
        BigDecimal csl = hi.subtract(r); // go down to cross line
        if (csl.compareTo(lo) > 0 && csl.compareTo(baseLine) > 0) { // case "cls == lo" should be excluded in case of unexpected order placement
            boolean ctp = CommonUtil.isCTPContract(productId);
            int q = sellQuantity;
            switch (gridType) {
                case GRID_TYPE_NEUTRAL:
                    placeOrder0(csl, ctp ? OpenClose.AUTO : OpenClose.UNKNOWN, q, OrderSide.SELL, market);
                    break;
                case GRID_TYPE_LONG:
                    tryClose(OrderSide.SELL, csl, q, market, ctp);
                    break;
                case GRID_TYPE_SHORT:
                    placeOrder0(csl, ctp ? OpenClose.OPEN : OpenClose.UNKNOWN, q, OrderSide.SELL, market);
                    break;
                default:
                    throw new IllegalArgumentException("bad grid type: " + gridType);
            }
        }
    }

    /**
     * @param csl current cross line
     * @param q   quantity to close
     * @param ctp {@code true} for CTP contracts or otherwise {@code false}
     */
    void tryClose(int side, BigDecimal csl, int q, Market market, boolean ctp) {
        boolean specialCtp = CommonUtil.belongSpecialCtpExchange(productId);
        PositionSum.QtyInfo closeable = ctx.positionService().closeable(account, productId, hedgeFlag, side, specialCtp);
        int yq = closeable.getYesterdayQty();
        int tq = closeable.getTodayQty();
        int oc;
        if (specialCtp) {
            oc = OpenClose.CLOSE_TODAY;
            if (yq > 0) { // consume yesterday qty first
                placeOrder0(csl, OpenClose.CLOSE_YESTERDAY, Math.min(yq, q), side, market);
                q = Math.min(q - yq, tq);
            } else {
                q = Math.min(q, tq);
            }
        } else {
            q = Math.min(q, tq + yq);
            oc = ctp ? OpenClose.CLOSE : OpenClose.UNKNOWN;
        }
        if (q > 0) {
            placeOrder0(csl, oc, q, side, market);
        }
    }

    /**
     * (symmetric to {@link #watchUp})
     */
    void watchDown(BigDecimal p0, BigDecimal p, Market market) {
        // calculate intersection [p, p0] ∩ [floor, ceiling]
        BigDecimal lo = trim2greater(floor, p);
        BigDecimal hi = trim2smaller(ceiling, p0);
        if (lo.compareTo(hi) > 0) {
            return;
        }
        BigDecimal exactDownwardStep = stepType == NewOrderSingleOuterClass.NumberType.NUMBER_TYPE_EXACT_VALUE
                ? downwardStep
                : percentBaseLine(downwardStep);
        BigDecimal r = lo.subtract(baseLine).remainder(exactDownwardStep);
        if (r.signum() > 0) {
            r = r.subtract(exactDownwardStep); // shift complement
        }
        BigDecimal cl = lo.subtract(r); // go up to cross line
        if (cl.compareTo(hi) < 0 && cl.compareTo(baseLine) < 0) {
            boolean needOpenClose = CommonUtil.isCTPContract(productId);
            int bq = buyQuantity;
            switch (gridType) {
                case GRID_TYPE_NEUTRAL:
                    placeOrder0(cl, needOpenClose ? OpenClose.AUTO : OpenClose.UNKNOWN, bq, OrderSide.BUY, market);
                    break;
                case GRID_TYPE_LONG:
                    placeOrder0(cl, needOpenClose ? OpenClose.OPEN : OpenClose.UNKNOWN, bq, OrderSide.BUY, market);
                    break;
                case GRID_TYPE_SHORT:
                    tryClose(OrderSide.BUY, cl, bq, market, needOpenClose);
                    break;
                default:
                    throw new IllegalArgumentException("bad grid type: " + gridType);
            }
        }
    }

    @Override
    Map<String, Object> uniqueFields() {
        Map<String, Object> map = getCommonGridFields();
        map.put(F_GRID_TYPE, gridType);
        map.put(F_STEP_TYPE, stepType);
        map.put(F_UPWARD_STEP, upwardStep);
        map.put(F_DOWNWARD_STEP, downwardStep);
        return map;
    }

    void check0(BigDecimal f, BigDecimal bl, BigDecimal c, BigDecimal u, BigDecimal d) throws TradingException {
        if (bl == null) {
            throw new TradingException(ErrorCode.BUSINESS_ERROR, "Base line is required");
        } else if (c != null && f != null && c.compareTo(f) <= 0) {
            throw new TradingException(ErrorCode.BUSINESS_ERROR, "Ceiling must be greater than floor");
        } else if (u == null || u.signum() <= 0) {
            throw new TradingException(ErrorCode.BUSINESS_ERROR, "Upward step must be positive");
        } else if (d == null || d.signum() <= 0) {
            throw new TradingException(ErrorCode.BUSINESS_ERROR, "Downward step must be positive");
        }
    }

    @Override
    void checkAndPrepare() throws BusinessEx {
        if (missionId != null) {
            throw new BusinessEx("Grid order cannot be attached to a mission");
        }
        check0(floor, baseLine, ceiling, upwardStep, downwardStep);
    }

    BigDecimal percentBaseLine(BigDecimal p) {
        BigDecimal b = this.baseLine;
        return b.multiply(p).multiply(new BigDecimal("0.01"));
    }

    @Override
    void reportUnique(OrderReport report, NewOrderSingle nos) {
        QIGrid data = new QIGrid();
        data.setGridType(gridType);
        data.setBaseLine(baseLine);
        data.setBuyPriceStrategy(buyPriceStrategy);
        data.setSellPriceStrategy(sellPriceStrategy);
        data.setBuyQuantity(buyQuantity);
        data.setSellQuantity(sellQuantity);
        data.setCeiling(ceiling);
        data.setFloor(floor);
        data.setStepType(stepType);
        data.setUpwardStep(upwardStep);
        data.setDownwardStep(downwardStep);
        nos.setQiGrid(data);
    }

    @Override
    int getType() {
        return SmartOrderType.GRID;
    }

    @Override
    String generateSuffix() {
        return "#GR_" + UUIDUtil.generate(6);
    }

    @Override
    void beforeModify(NewOrderSingle nos) throws TradingException {
        checkLifecycleInvariant(nos);
        QIGrid grid = nos.getQiGrid();
        if (grid == null) {
            return;
        }
        if (grid.getGridType() != this.gridType) {
            throw new TradingException(ErrorCode.BUSINESS_ERROR, "Grid type cannot be modified");
        }
        check0(grid.getFloor(), grid.getBaseLine(), grid.getCeiling(),
                grid.getUpwardStep(), grid.getDownwardStep());
    }
}
