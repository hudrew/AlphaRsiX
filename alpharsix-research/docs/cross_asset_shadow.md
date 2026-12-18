# XAUUSD 跨资产影子实验

此脚本仅在授权的离线开发资料上运行，不请求行情、不读取封存 HOLDOUT／BLIND、不修改现行黄金预测，也不向网页加载模型或概率。结果固定 `active: false`、`promotionAllowed: false`。即使输入声明真实行情，也不能替代独立签名、成本与权限审查。

```bash
python3 alpharsix-research/tools/research_cli.py cross-asset-shadow PLAN.json APPROVED_DEV_QUOTES.jsonl NEW_REPORT.json
```

目标文件不得已存在。只需 Python 3 标准库和系统 IANA 时区数据（没有时区表时不伪造伦敦或纽约时段）。

## 输入契约

- 计划是一个 JSON 对象：`schema: "cross-asset-shadow-plan-v1"`；`train`、`valid`、`oos` 分别是左闭右开的 UTC 毫秒双元素数组，依时间顺序排列，相邻分区至少留 60 分钟间隔。此处 OOS 是可供研究的独立开发样本，不是封存盲测。
- 必须预登记三个 `thresholdBp` 键（字符串 `"5"`、`"15"`、`"60"`，正数，基点），定义未来黄金中间价上涨、下跌与震荡的噪声带。可选配置：`groups`（默认 `["dollar","rates","silver"]`；另可选 `energy`、`equity`）、`coverage`（默认 0.5，范围 0.1～1）、`stepMinutes`（默认 1，范围 1～60）、`maxAgeMs`（默认 90000，范围 1000～180000，兼作同流缺口上限）。`verifiedExecutionCostBp` 仅在实际已独立复核成本时填入，否则省略；支持的结果仍只是报价侧成本诊断。
- 报价行 `type: "quote"`：`asset` 取 `XAUUSD/DXY/US10Y/XAGUSD/WTI/NASDAQ`，填 `quoteTimeUtcMs`、`receivedAtUtcMs`、`availableAtUtcMs`、`value`、`source`、`contract`、`sessionId`、`provenance`。各品种的报价时间严格递增、可用时间非递减；报价 ≤ 接收 ≤ 可用。来源、合约及会话边界必须真实反映底层口径，不能把远期、CFD、指数或代理续成同一序列。US10Y 的值是百分数单位（例如 4.25 表示 4.25%），不是期货价格或小数比例。XAUUSD 可另加成对的 `bid`、`ask`。来源声明可为 `BROKER_NATIVE`、`LICENSED_NATIVE`、`DELAYED`、`SYNTHETIC`、`UNKNOWN`，声明不构成证明。
- 可选 `type: "existing"`：提供与决策时点恰好匹配的既有黄金基线，必须预先冻结：`issuedAtUtcMs`、`availableAtUtcMs` 都等于该比较时点，`horizonMinutes` 为 5、15 或 60，`probabilities` 的 `DOWN/FLAT/UP` 之和为 1。不能拿当前跨八周期总分替代期限基线，也不要为事后补的数据伪造时间。无足量同批条目就报缺失，不宣称已经胜过当前模型。
- 可选 `type: "event"`：`decisionUtcMs`、`availableAtUtcMs`、`risk: "HIGH"`；仅对时间戳确切匹配、且当时已知的决策时刻不出判断。需要传入实际屏蔽的所有时点，不将事件后的结果倒填到历史。
- 单行上限 8192 字节、最多 300000 行。脚本拒绝重复键、声明之外的数据、超范围时间，以及名称或解析后路径含 HOLDOUT/BLIND 的输入。实际的盲测隔离仍依赖独立目录、权限及批准过程，不依赖文件名。

## 结果口径

报告协议是 `cross-asset-shadow-report-v2`，输入计划协议不变。每个期限的 `counts.<train|valid|oos>.planned_grid` 为指定半开区间内 **所有** UTC 决策网格时刻，含右缘、事件、预热、断源和重叠。两段间隔的网格由 `embargo_grid_slots` 单列，不参与任何区间的比例；`full_grid_including_embargo` 为三段加两段间隔之和。

- **互斥去向**：右缘未成熟 → 已知高风险事件 → 未结束预热 → 重叠 → 黄金不可用 → 因子不可用 → 可评估。每个计划时刻只计一次。另记录已过预热、黄金已有当时可用数据、所需行情齐全三种非互斥的就绪计数，避免把事件或重叠导致的不出判断误写成断源。这里是离线数据就绪，不是服务运行状态。
- **模型当时会做什么**：每个变体在各自可用因子上模拟其冻结策略；`oos_decision_accounting` 区分没有资格、能判断但没有运行、低置信不发、发出且能结算、发出但不能结算。主覆盖率 `issued_coverage_full_grid = issued / planned_grid`；`issued_coverage_eligible_only` 是辅助口径，不能冒充全网格覆盖。即使未运行仍保留分母和未运行原因。
- **结果比较**：固定正则化三分类回归只用共同 TRAIN 的已结算样本拟合；各变体用 VALID 当时可见的特征冻结置信分差阈值，不按后来是否能结算选择样本。OOS 即使暂不够评估准确度，也照样记录满足该冻结策略的发出和未结算。已就绪时刻先保留相应的非重叠窗口，后来缺少结算不会改变该窗口。震荡是方向类别；不发出不算震荡或命中。各变体的 `oos_fixed_threshold` 只计自身已结算结果；`oos_equal_count_retrospective` 才是共同已结算且等出信号数量的横向诊断，不是实时可复制的策略。缺少既有基线时仍可对比 XAU-only，不替代三组正式验收。

输出每类准确/召回、覆盖/不出判断占比、未校准 Brier 与分桶诊断，以及固定因子组留一剔除、配对 UTC 日块重抽样区间。样本太少或不足 10 天块时不出区间；区间为探索结果，即使表面提分也不能直接授权启用。报价侧经济诊断仅使用已声明成本、原生 XAUUSD 双边报价且报价时间精确匹配标签起点与终点的行；没有证据输出 null。该诊断不证明订单延迟、真实费用、成交、盈利或执行可行。

```bash
cd alpharsix-research
uv run --frozen python -m pytest tests/evaluation/test_cross_asset_shadow.py
```
