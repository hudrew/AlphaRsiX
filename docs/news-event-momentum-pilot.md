# 黄金宏观事件三秒顺势模拟策略（研究试点）

> 本模块仅用本地 CSV 与明确声明的成本假设进行**离线、只读、假想成交**，无 MT5 连接、无下单、无候选晋升、无自动导入归因数据库。所有结果均为研究草稿；合成数据仅证明计算逻辑，不证明盈利。现有 α-Rsi 的实盘、盲测及策略 Core 保护规则不变。

## 目标与流程

针对 CPI、非农、FOMC 等不同事件，按实际发布时刻（UTC 毫秒）独立记录。研究假设不是预测公布值，而是：**已观察到发布后三秒的净价格冲击，是否有扣除成本后延续的优势？**

1. 事件发布前最近有效双边报价为基准，事件公布后第 3 秒起第一条满足新鲜度的 Tick 决定方向；只使用当时已经可用的消息，缺报价/消息时间不清晰则标不可评价。
2. 以相对价差 bps 作为阈值，避免黄金绝对价格随年份变化导致不可比。输出同时保留报价货币的净变动供检查。阈值为研究输入，绝非经过验证的交易参数。
3. 涨幅达阈值则假想买入，跌幅达阈值则假想卖出；点差超过上限则跳过。按明确延迟等待入场报价，买入用 Ask、卖出用 Bid；按固定持有时长首次可用报价反向结算，扣双边不利滑点和来回佣金假设。
4. 每个事件最多一条记录，重叠事件标不可评价（后续可建联合事件组），无触发机会记 0，未知或缺行情记 null，不用假数据补齐。固定持有时长只是初始可证伪的基准，不承诺最佳出场。
5. 同类事件按事件/交易日划分 TRAIN、VALID，冻结观察时长、阈值、风险退出和成本口径再验证。独立 HOLDOUT 不在本程序范围内。不能把同一事件的 Tick 数当独立事件数。

## 运行合成试点

在仓库根目录执行（Python 3.12，无新增依赖）：

```bash
cd alpharsix-rsi-agent
PYTHONPATH=src python -m alpharsix_rsi.analytics.news_event_pilot \
  --ticks tests/fixtures/news_event_pilot/ticks.csv \
  --events tests/fixtures/news_event_pilot/events.csv \
  --output /tmp/news-event-demo.json --source synthetic-fixture --symbol XAUUSD \
  --dataset-role SYNTHETIC --observe-ms 3000 --horizon-ms 3000 \
  --min-move-bps 4 --max-spread-bps 3 --execution-delay-ms 1000 \
  --max-quote-gap-ms 1000 --slippage-bps-each-side 0.25 \
  --commission-bps-round-trip 0.5
```

Windows PowerShell：先 `Set-Location alpharsix-rsi-agent`，再 `$env:PYTHONPATH = 'src'`，将上述命令写成一行，输出路径换成未存在的 `news-event-demo.json`。示例相对阈值 4 bps 在 2000 的报价时相当于 0.80 的价格变动，**不是推荐开仓阈值**。输出已存在时拒绝覆盖；报告记录输入 SHA-256、声明来源、角色和所有试验参数。来源/角色为操作者声明，不是认证或签名证明。测试命令：

```bash
PYTHONPATH=src python -m unittest discover -s tests/unit -p test_news_event_pilot.py -v
```

## 数据入口

- Tick CSV：`utc_ms,bid,ask`。必须明确券商、品种、时钟来源、报价精度；UTC 毫秒严格递增、双边报价真实可复核。不接受重复时间戳的排序不明数据，后续原生 Tick 需要单独保留序列编号。先按事件窗口切片，不要把十年历史一次加载进内存。
- 事件 CSV：`event_id,event_type,release_utc_ms,available_utc_ms`。实际发布时间不等于预定时间，available 表示研究时可获知事件的时间，不得根据历史最新网页事后假定零延迟。没有证据就保持未测。CPI、NFP、FOMC 应按类别独立评价。同秒多个发布不能当独立机会。
- 报告中的 `MODELED_CLOSED` 是固定时长、报价与假定成本的模拟收盘，不是实际成交，不可直接当作 LIVE/BACKTEST 成交快照导入。真 Broker Tick/回测证据、实际滑点以及数据授权、时钟/事件源的前置校验仍需单独做。

## 怎么进入 AlphaRsi 研究闭环

| 阶段 | 工作与验收 |
|---|---|
| 1. 原始基准 | 本试点仅验证三秒顺势、成本、因果时序，按事件记录全部机会。先把 CPI/NFP 等历史事件正确对齐，避免把模拟值当真实。 |
| 2. 真 Tester 基准 EA | 独立 Portable MT5、真实 Tick 质量核验、实际时钟，编写仅允许 Tester 的事件 EA。基准 EA 固定规格；真实开平仓用已有 FeatureSnapshot 合约记录，事件 ID、已知时间、冲击量放入可审计扩展。不能拿本程序的模型收益替代真实 Tester 结果。 |
| 3. 归因 | 真实已完成交易与合成、未结算分开。过滤未成交机会仍留作对照。消息与价格特征必须在决策时已知；未知单独分组但不用于推导入场规则。 |
| 4. 进化 | L1 仅搜索冻结范围内的观察/冲击/持有/成本相关配置；先不改进场逻辑和 Core。每次候选与原基准在相同事件、成本、数据范围对比。冻结每个候选、事件版本、成本及分折。 |
| 5. 证据 | 逐折报告完整、回执对应真实任务与候选、独立标签与成本压力、控制试错次数；一次性盲测必须等候选绑定与独立执行器修复并验证。样本不足标证据不足，不进入候选晋升。 |
| 6. 模拟盘 | 经独立验证后，人工在隔离模拟账户部署原版和候选版，观察两组同类事件。禁止自动更换实盘参数或下单。 |

第 1 阶段已实现独立算法与合成回归。另有 [独立 DEMO EA 与同步器草案](../scripts/mql5/AlphaRsiNewsDemo/README.md)，仍需 Windows 编译、真实模拟账户与归因联调；不声称第 2–6 阶段已验收。核心依据： [MetaTrader 5 的真实及生成 Tick](https://www.metatrader5.com/en/terminal/help/algotrading/tick_generation) 和 [多重测试选择偏差研究](https://ssrn.com/abstract=2460551)。
