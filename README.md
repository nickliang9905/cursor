# fix-chain

多个 Spring Boot 服务通过 **FIX 协议串联**，用 **QuickFIX/J** 作为 FIX 引擎、**Redis** 作为存储，演示如何做到
**「一个订单在整个链路里只有一份权威数据」**，以及**改单 / 撤单如何锚定到上一个请求的订单**。

- 技术栈：Spring Boot 2.5.2 + JDK 8 + QuickFIX/J 2.3.1 + Redis（Spring Data Redis / Lettuce）
- FIX 版本：FIX 4.4

---

## 1. 链路拓扑

```
 fix-client-sim        fix-gateway            fix-router           fix-exchange-sim
   (initiator)   FIX    (acceptor:9880)  FIX   (acceptor:9881) FIX   (acceptor:9882)
      CLIENT  ───────▶  GATEWAY  ───────▶     ROUTER   ───────▶      EXCHANGE
              ◀───────           ◀───────              ◀───────
              执行回报            执行回报              执行回报

                         ▼ 读写「唯一一份订单」
                   ┌─────────────────────────┐
                   │   Redis  order:{GOID}    │  ← 单一权威数据 (只有 gateway 写)
                   └─────────────────────────┘
```

每个方框都是一个独立的 Spring Boot 进程，通过 FIX 串联。

| 模块 | 角色 | 端口 | 说明 |
|---|---|---|---|
| `fix-common` | 公共库 | - | 领域模型、Redis 订单库、幂等、分布式锁、QuickFIX/J 工厂 |
| `fix-gateway` | 入口 | 9880 (acceptor) | 生成 GOID，**唯一持有订单聚合**，client acceptor + router initiator |
| `fix-router` | 中间跳 | 9881 (acceptor) | 只透传 GOID + 重写本跳 ClOrdID，不复制订单 |
| `fix-exchange-sim` | 交易所模拟 | 9882 (acceptor) | 自动回报，保持 `OrderID(37)` 在改单链里不变 |
| `fix-client-sim` | 客户端脚本 | - | 自动跑 下单 → 改单 → 撤单 并打印回报 |

---

## 2. 核心设计：一个订单只有一份数据

三层锚点，从最易变到最稳：

```
第1层(会话内)  ClOrdID 链       每跳都不同，A→B→C→D，只作技术锚
第2层(交易所)  OrderID(37)     一条改单链里不变
第3层(全局)    GOID            贯穿整条链路 + 全生命周期   ★ 真正的锚
```

1. **GOID（Global Order ID）**：`GoidGenerator` 在入口用 Redis `INCR` 生成，随后用**自定义 FIX tag `11000`** 透传给每一跳，所以即便每跳 `ClOrdID` 不同，GOID 始终不变。
2. **集中式订单库**：`RedisOrderStore` 把订单存成 `order:{GOID}` 一条 JSON 记录，**只有 gateway 写**。router / exchange 不复制订单，只透传 GOID + 维护自己的 `ClOrdID↔GOID` 映射（`HopMappingStore`）。这就是「串联但只保存一份，各服务去取这份数据」。
3. **幂等**：`IdempotencyService` 用 `SenderCompID+ClOrdID`（入口）/ `ClOrdID`（改撤）去重，FIX 重传或客户端重复点击都不会产生第二份订单。
4. **一致性**：`RedisDistributedLock` 对同一 GOID 的所有写操作串行化；`OrderState` 状态机 + `ExecID` 去重防止旧回报覆盖新状态。

---

## 3. 改单 / 撤单如何锚定「上一个请求」

FIX 标准机制 + 串联链路的「每跳重写」：

- 每次改单(`35=G`)/撤单(`35=F`)都生成**新的** `ClOrdID(11)`，并用 `OrigClOrdID(41)` 指向**当前生效的上一个** ClOrdID。
- **跨会话不能照抄 `OrigClOrdID`**：每一跳都用「本跳自己维护的当前下游 ClOrdID」重写 `11/41`（见 `HopMappingStore.currentDown()`）。跨服务锚定统一靠 GOID。
- **只有收到接受回报后才推进** `currentClOrdId`（`ExecType=Replaced/Canceled`），保证下一次改撤锚到正确的值。
- **在途竞态**：`gateway` 对同一 GOID 加分布式锁；若已有 Pending 请求在途，新的改撤请求会被拒绝（`OrderCancelReject`），实现串行化（策略1）。
- **拒绝回滚**：收到 `OrderCancelReject(35=9)` 时，用其 `OrdStatus(39)` 把状态回滚到真实值，且**不推进** ClOrdID 链。

一次改单在链路里的标识演化：

```
client:   ClOrdID=C2  OrigClOrdID=C1        (客户端链)
gateway:  ClOrdID=GW-{goid}-1  Orig=GW-{goid}-0   透传 tag11000=GOID
router:   ClOrdID=RT-{goid}-1  Orig=RT-{goid}-0   透传 tag11000=GOID
exchange: OrderID(37) 全程不变
回报沿原路返回，每跳把 ClOrdID 翻译回上游用过的值 (HopMappingStore d2u 映射)
```

---

## 4. 运行

### 前置

```bash
# JDK 8 + Maven + Redis
sudo apt-get install -y openjdk-8-jdk maven redis-server
sudo service redis-server start      # 或 redis-server --daemonize yes
export JAVA_HOME=/usr/lib/jvm/java-8-openjdk-amd64

mvn -DskipTests package
```

### 按顺序启动（每个一个终端）

```bash
# 1) 交易所模拟 (最下游先起)
java -jar fix-exchange-sim/target/fix-exchange-sim-1.0.0.jar
# 2) 路由
java -jar fix-router/target/fix-router-1.0.0.jar
# 3) 网关 (入口)
java -jar fix-gateway/target/fix-gateway-1.0.0.jar
# 4) 客户端脚本：自动跑 下单->改单->撤单
java -jar fix-client-sim/target/fix-client-sim-1.0.0.jar
```

客户端日志会打印每一步的回报，例如：

```
==> NewOrderSingle clOrdId=C1-... BUY 100 AAPL @ 10.00
<== ExecReport clOrdId=C1-... orderId=EX-1 execType=0 ordStatus=0 leaves=100 cum=0 GOID=G20260701-1
==> CancelReplace clOrdId=C2-... orig=C1-... -> 150 @ 10.50
<== ExecReport clOrdId=C2-... orderId=EX-1 execType=5 ordStatus=0 leaves=150 cum=0 GOID=G20260701-1
==> Cancel clOrdId=C3-... orig=C2-...
<== ExecReport clOrdId=C3-... orderId=EX-1 execType=4 ordStatus=4 leaves=0 cum=0 GOID=G20260701-1
```

注意：三步的 `GOID` 与交易所 `orderId` 全程不变 —— 证明「同一个订单只有一份数据」。

### 查看那一份订单

```bash
redis-cli KEYS 'order:*'
redis-cli GET order:G20260701-1
```

---

## 5. ExecutionReport 字段太多怎么处理？

`ExecutionReport(35=8)` 要回显大量订单属性 + 执行结果。**不要整包盲拷**（Header/Trailer、`ClOrdID`、`TransactTime` 等不能照抄，重复组要按组拷）。本工程给出两种可组合的做法：

- **方式 B：从请求直接回显 tag**（在生成回报的服务，即 `fix-exchange-sim`）——`FixFieldCopier.copyOrderAttributes(request, execReport)` 用白名单把 `Account/Symbol/Side/OrderQty/OrdType/Price/TimeInForce/...` 等平铺字段以「字符串到字符串」的方式搬过去（QuickFIX/J 里所有字段底层都是字符串，`getString(tag)`→`setString(tag,v)` 最安全），重复组 `NoPartyIDs(453)` 用 group-aware 方式拷。
- **方式 A：从「那一份订单」重建（推荐）**（在 `fix-gateway`）——面向客户端的 ExecReport 的订单属性从权威库 `order:{GOID}` 取，执行结果字段（`ExecID/ExecType/OrdStatus/CumQty/LeavesQty/AvgPx`）从入站回报取。好处：部分成交/多笔回报/跨跳都一致，不依赖下游是否回显齐全；改单被接受时会把新 `OrderQty/Price` 同步回订单，回报永远完整一致。

### 5.1 `35=D` 的「共同字段」如何回到 `35=8`

`OrderQty/Price/Symbol/Side/OrdType` 这几个字段网关本来就以强类型列存在订单里、回报里逐条重建。但 `35=D` 里还有一批**共同字段**（`Account(1)/Currency(15)/HandlInst(21)/SecurityIDSource(22)/SecurityID(48)/TimeInForce(59)/ExDestination(100)/MinQty(110)/MaxFloor(111)` 以及重复组 `NoPartyIDs(453)`）——它们既不是执行结果，也没有强类型列。以前网关在入口会**重建**一条精简的下游 `NewOrderSingle`，这些共同字段没被带下去，于是在回给客户端的 `35=8` 里丢失。

现在的处理（方式 A + B 组合，端到端）：

1. **入口暂存**：网关收到 `35=D` 时用 `FixFieldCopier.extractCommonFields(...)` 把这些共同字段（`tag→字符串`）存进权威订单 `order:{GOID}.commonFields`。
2. **透传下游**：出站的 `NewOrderSingle / CancelReplace / Cancel` 都用 `FixFieldCopier.copyOrderAttributes(request, out)` 把共同字段（含 `NoPartyIDs` 重复组）带到 router / exchange，`exchange-sim` 因此也能原样回显（方式 B）。
3. **回报重建**：网关收到入站 `35=8` 时，先把回报里回显的共同字段合并回订单（与 `OrderQty/Price` 一样「以回报为准」刷新），再从 `order.commonFields` 把它们平铺回客户端 `35=8`，最后才 set 强类型字段覆盖 `OrderQty/Price`。因此**即使客户端只在首个 `35=D` 里带了这些字段，后续的改单 / 撤单回报也始终带着它们**。

代码：`fix-common/.../fix/FixFieldCopier.java`（`extractCommonFields/applyCommonFields/COMMON_ATTRIBUTE_TAGS`）、`fix-common/.../model/Order.java`（`commonFields`）、`GatewayFixApplication`（暂存 / 透传 / 重建）、`ExchangeFixApplication`（方式 B 回显）。

客户端脚本首个 `35=D` 现在会带 `Account=ACC1 / Currency=USD / TimeInForce=DAY / HandlInst=1`，运行后三条回报（下单 / 改单 / 撤单）都能看到：

```
<== ExecReport clOrdId=C1-... execType=0 ordStatus=0 symbol=AAPL ordType=2 orderQty=100 price=10 account=ACC1 tif=0 ccy=USD ... GOID=G...-1
<== ExecReport clOrdId=C2-... execType=5 ordStatus=0 symbol=AAPL ordType=2 orderQty=150 price=10.5 account=ACC1 tif=0 ccy=USD ... GOID=G...-1
<== ExecReport clOrdId=C3-... execType=4 ordStatus=4 symbol=AAPL ordType=2 orderQty=150 price=10.5 account=ACC1 tif=0 ccy=USD ... GOID=G...-1
```

`redis-cli GET order:{GOID}` 里能看到 `"commonFields":{"1":"ACC1","15":"USD","21":"1","59":"0"}`。

代码：`fix-common/.../fix/FixFieldCopier.java`、`ExchangeFixApplication`（方式 B）、`GatewayFixApplication` 的 ExecReport 构建（方式 A）。运行后客户端日志可见回报已带 `symbol/ordType/orderQty/price`，且改单后 `orderQty` 变为 150。

## 6. 生产化建议（本示例为求简洁未全部实现）

- QuickFIX/J 消息存储改用 `JdbcStoreFactory` 或文件存储，保证序列号/重传跨重启不丢（本示例用 `MemoryStoreFactory`）。
- 在途竞态可改为「排队」而非「拒绝」以降低拒单率。
- 订单库可加乐观锁版本号的 CAS（`Order.version` 已预留）与 Redis 持久化/主从。
- GOID 可换成 Snowflake；跨机房建议事件溯源（Kafka，以 GOID 为分区键）。

---

## 7. 代码导览

- `fix-common/.../id/GoidGenerator.java` — 全局订单号
- `fix-common/.../store/RedisOrderStore.java` — 唯一权威订单库
- `fix-common/.../store/HopMappingStore.java` — 每跳 ClOrdID↔GOID 映射（含 d2g/d2u/cur/u2g）
- `fix-common/.../lock/RedisDistributedLock.java` — 同一 GOID 串行化
- `fix-common/.../fix/FixFieldCopier.java` — ExecReport 字段回显（白名单 + 重复组）
- `fix-gateway/.../GatewayFixApplication.java` — 入口：建单/改单/撤单/回报，状态机与链推进
- `fix-router/.../RouterFixApplication.java` — 中间跳：透传 GOID + 重写 ClOrdID
- `fix-exchange-sim/.../ExchangeFixApplication.java` — 自动回报，OrderID 稳定
