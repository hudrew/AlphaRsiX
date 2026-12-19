# AlphaRsiX XAUUSD 单品种先行与多市场扩展实施方案

[文档索引](README.md) · [02 技术架构](02-AlphaRsiX-技术架构设计说明书.md) · [04 实施与验收方案](04-AlphaRsiX-项目实施与验收方案.md) · [05 工程目录与重构边界](05-AlphaRsiX-工程目录与重构边界.md) · [08 P0 差距跟踪](08-AlphaRsiX-P0差距与验收跟踪.md) · [09 受控自进化方案](09-AlphaRsiX-受控自进化研究与自适应策略方案.md) · [11 短线/超短线挖掘方案](11-AlphaRsiX-XAUUSD短线与超短线原生策略挖掘方案.md)

> **历史归档（2026-12-19 已退场）**：本方案中改造的旧盈利因子研究链路（`AlphaReplay`、`ResearchPartition`、`AlphaSettlement`、`alpharsix-research`）已于 `b645107` 移除。本文保留作多市场去硬编码设计原则的历史参考（“严禁在核心引擎写黄金特判分支”仍为有效红线）。
>
> 2026-12-14 · 历史实施方案。核心原则：**将 `XAUUSD` 作为通用多市场架构的 1 号单品种试点配置（`SINGLE_INSTRUMENT_PILOT`），严禁在核心引擎或指标层编写任何黄金特化 `if/else` 分支。** 通过消除研究链路的 4 品种硬编码并泛化为 `1..N` 品种 + 声明式市场规则，实现“先以 1/4 数据与调试成本跑通 `XAUUSD` 全链路，后续无缝扩展外汇直盘/交叉盘、加密现货、期货与股票/ETF”。

---

## 1. 现状诊断：阻碍单品种先行与多市场扩展的 5 处硬编码

核心引擎（`alpharsix-engine`、`alpharsix-indicator`）、前端 17+1 页面、MT5 控制面与回测存档，以及 Python 统计主循环（`statistics_alpha.py`）均已天然支持 `1..N` 品种驱动。当前卡点集中在研究回放与对账链路的 5 处固定假设：

| 编号 | 代码位置 | 当前硬编码假设 | 影响范围 |
|---|---|---|---|
| **H1** | `AlphaReplay.java`（Plan 校验与配置入口） | 强制 `symbols.size() == 4`、强制包含 `fxSymbol`、强制正则 `[A-Z]{6}`、写死读取 `alpha-001.yaml` | 无法单跑 `[XAUUSD]`；无法支持 `BTCUSDT`、`AU2606`、`MESM26`、`600519.SH` 等非 6 字母代码 |
| **H2** | `AlphaReplay.java`（时钟与会话构造） | 写死 `BrokerTimeConverter.defaultUsDstEet()`、`DailyRolloverMode.NY_CLOSE`、`TradingSession.NY_17_V2` | 无法支持 7×24 加密（`UTC_00`）、期货夜盘与股市交易日历 |
| **H3** | `ResearchPartition.java`（分区证明校验与绑定） | 写死 `clock == "US_DST_EET"`、`calendar == "NY_17_V2"`，资产类型固定 `"SPOT"` | 跨市场元数据准入直接拒收 |
| **H4** | `AlphaSettlement.java`（汇率文件加载与佣金） | 无条件读取 `fxSymbol + ".bin"`（如 `USDJPY.bin`）；佣金仅支持每手固定美元 | `XAUUSD` 本身 USD 计价（汇率恒为 1）却被迫依赖 `USDJPY.bin`；未来加密/股票比例手续费无扩展口 |
| **H5** | `research.py`（输入宇宙与汇率校验） | 写死 `set(symbols) == {'XAUUSD','EURUSD','USDJPY','GBPJPY'}` 且无条件打开 `fxSymbol.bin` | Python 侧拒绝单品种试点或新市场清单 |

---

## 2. 总体设计：去硬编码泛化（零破坏向后兼容）

所有改动必须**100% 保持既有 `alpha-001.yaml`（4 品种合成基线）与 `verify.sh` 全绿兼容**，新增试点与多市场能力全部由配置和规则注册表驱动：

### 2.1 Plan 计划与品种池泛化
1. **多计划文件支持**：`AlphaReplay` 保留默认读取 `alpha-001.yaml`，同时支持显式传入计划文件（例如 `--plan xauusd-pilot.yaml` 或配置目录内指定计划名）。
2. **通用品种校验**：
   * `symbols.size() >= 1`（去重，禁止空列表）；
   * 代码格式放宽为 `[A-Z0-9._-]{2,24}`，统一覆盖外汇、贵金属、带券商后缀符号、加密现货、期货具体月份合约与股票/ETF。
3. **范围标签显式声明**：在 `manifest.json` 与报告中记录 `universe_scope`（`SINGLE_INSTRUMENT_PILOT` / `MULTI_SYMBOL_FAMILY`），避免单品种结果被误读为跨品种通用证据。

### 2.2 按需汇率折算与可插拔费用模型
1. **按需 FX 折算（`fxPairs`）**：
   * Plan 新增 `accountCurrency`（默认 `USD`）与可选 `fxPairs: Map<String, String>`（如 `JPY: USDJPY`、`CAD: USDCAD`），兼容旧字段 `fxSymbol`。
   * `AlphaSettlement` 与 `research.py` 按品种检查：若 `spec.quoteCurrency == accountCurrency`（如 `XAUUSD`、`EURUSD`、`BTCUSDT`、`AAPL`），汇率恒为 `1`，**不加载任何外部汇率 `.bin`**；仅当计价币 ≠ 账户币时才按 `fxPairs` 加载对应历史汇率文件，缺失则标 `MISSING_FX` 拒算。
2. **可插拔 `FeeModel`（预留多市场费用口）**：
   * 抽象轻量费用口径枚举：`PER_LOT`（外汇/贵金属每手固定佣金，兼容现行 `commissionPerLotUsd`）与 `BPS_OF_NOTIONAL`（加密现货/股票按名义成交额万分比收费），并保留 `taxes` 与 `financing` 显式项。

### 2.3 声明式时钟、交易日历与资产类型注册表
* `ResearchPartition` 与 `AlphaReplay` 将 `clock`（如 `US_DST_EET`、`UTC`、`EXCHANGE_LOCAL`）、`calendar`（如 `NY_17_V2`、`UTC_00`、`SHFE_NIGHT`、`NYSE_EQUITY`）和 `instrumentType`（`SPOT`、`FUTURES`、`EQUITY`、`ETF`、`PERP`）改为从版本化规则注册表查表解析，禁止在校验代码中写死外汇字符串。

---

## 3. 实施顺序与优先级矩阵

为兼顾**最快跑通 `XAUUSD` 真实闭环**、**不陷入重型平台建设泥潭**、**不损失未来扩展性**，统一按以下优先级串行推进关键路径、并行推进准备项：

| 优先级 | 阶段代号 | 核心任务 | 关键交付与代码入口 | 前置依赖 | 预计工作量 | 状态 / 策略 |
|---|---|---|---|---|---|---|
| **P0-1（最高）** | 链路泛化 | 消除 `H1～H5` 硬编码，支持 `1..N` 品种、按需 FX、声明式日历与 `FeeModel`；新增 `xauusd-pilot.yaml` 与 L1/L2 快速验证脚本 | `AlphaReplay`、`ResearchPartition`、`AlphaSettlement`、`research.py`、单品种/按需汇率单测 | 无（可立即开工） | 1～2 天 | **立刻执行**（保持 4 品种 `verify.sh` 兼容） |
| **P0-2（最高）** | XAUUSD 数据与口径 | 导入 `XAUUSD` 真实合规双边报价（训练/验证 + 物理锁定末 2 月保留区）；补齐 `D03/D04` 真实交易日历、连续 3 根有效 M5、跨日费、双基线、五分层、B 专属单持仓曲线与功效脚本 | `data/train_xauusd/`、`XAUUSD.json`、`AlphaSettlement`、`statistics_alpha.py` | P0-1 + 真实 XAUUSD 报价 | 3～5 天 | **核心卡点**（决定是否有真实研究结论） |
| **P0-3（高）** | XAUUSD 全链路贯通 | 跑通 `XAUUSD` 六环节闭环：全 8 周期引擎三维评分 → 真实结算双语对账 → 基础特征宽表/预物化标签导出（L1 秒级脚手架）→ 看板复盘 → 本机 MT5 隔离模拟器护盾与回测存档 | `BacktestRunner`、`AlphaReplay`、`base_features/base_labels.parquet`、`/matrix`、`/chart`、`/mt5-trading`、`/mt5-backtest` | P0-2 | 2～3 天 | **首轮里程碑**（证明端到端可用） |
| **P0-4（中高）** | 4 品种扩展与 P0 退出 | 补齐 `EURUSD / USDJPY / GBPJPY` 真实报价，激活 `fxPairs`（`JPY: USDJPY`）跨品种同步重采样与 Holm 校正；完成 `S01～S04` 服务端制品校验与一次性保留区盲测 | 4 品种 `TRAIN` + `BLIND` 分区、`ResearchController`、`V3__research_tasks.sql` | P0-3 | 1～2 周 | 验证结论是否跨品种稳健 |
| **P1-1（中）** | 受控自进化闭环 (`E06`) | 在冻结宽表 + 预物化标签上运行离线受控自进化 MVP（`evolve.py` + 未来扰动自检 + `trials_log.jsonl` + 反思记忆库）；推进 [01 §7.2](01-AlphaRsiX-产品需求规格说明书.md) 首批剩余 10 个因子 (`E01`) | `alpharsix-research`、`alpharsix-ai`、`AT19` 反例回归 | P0-3（单品种可试跑），正式盲测依赖 P0-4 | 1～2 周 | **高业务价值**（先用 Lite 文件模式） |
| **P1-2（中）** | 在线行情自适应 & 跨市场 (`E03/E06`) | 扩展 MT5 多 Magic 槽位分状态自适应路由（人工审批版本 + `HALT` 绝对优先）；逐市场接入加密现货（`BTCUSDT`）→ 期货 → 股票/ETF（每市场独立规则与 `L0～L4` 等级） | `Mt5StrategyControlService`、市场规则适配器、`AT17`、`AT19` | P1-1 有 OOS 胜出策略 | 按市场迭代 | 逐个市场验收，零侵入核心引擎 |
| **P2（按需）** | 平台重型化与组合模型 (`S05/E02/E04`) | 仅在真实因子验证有效或扩为多人团队后，按需开启：剩余 26 张 `ah.*` 表、旧域 M2～M4 迁库、团队 OIDC 权限、多因子组合与永续合约 | Flyway 增量、旧域影子对账、`ah.evolution_*`、`model_version` | P0-4 & 真实 Alpha 证实 | 数周（分期） | **研发前期冻结**，避免过早中台化 |
| **P3（按压测）** | 运维压测、开源与扩容 (`O01～O03/E05`) | 1500万～3000万 Tick 单核压测、混合负载与 WAL 恢复（RPO/RTO）、开源许可证/敏感扫描；仅在实测瓶颈下评估独立节点/MQ/列存 | `verify.sh` 扩展、压测与容灾报告、发布矩阵 | 正式上线或开源前 | 按需安排 | 凭实测瓶颈决策 |

---

## 4. XAUUSD 端到端 6 环节验收清单（P0-3 里程碑）

1. **核心引擎与指标**：`XAUUSD` 真实训练区全 8 周期回放堆内存 ≤ 1 GB、单核 ≤ 4 分钟；`PrefixInvarianceTest`、`StreamingIndicatorEngineTest`、`StateMachineHysteresisAndHaltTest` 全绿；三维评分与 `HALT` 静默无异常。
2. **研究结算与双语对账**：`AlphaReplay`（`xauusd-pilot.yaml`）→ `research.py` 完成逐笔对账 0 差异；无 `USDJPY.bin` 也能正常完成 USD 计价结算；三档滑点、双基线与五分层输出完整。
3. **极速探索底座**：导出 `XAUUSD` 训练区 `base_features.parquet` 与预物化 `base_labels.parquet`；L1 单次因子评估 < 5 秒，未来扰动自检 100% 拦截泄露，`trials_log.jsonl` 自动留痕。
4. **后台看板与复盘**：`/matrix`、`/chart`（全套叠加指标与副图）、`/scorecard`、`/alerts`、`/research` 完整加载 `XAUUSD` 实测批次，无外部 CDN 与接口报错。
5. **MT5 护盾与回测存档**：隔离模拟器下 `AUTO_ALPHARSIX` 随 `XAUUSD` 五态正确输出开关；注入 `MICRO HALT`、断线、日亏熔断时强制 `PAUSE_NEW`；回测存档、曲线与 AI 诊断链路完整。
6. **边界与合规声明**：单品种试点报告醒目标注 `SINGLE_INSTRUMENT_PILOT`；`config/instruments.yaml` 保持三层继承（`global → PRECIOUS_METAL → XAUUSD override`），代码中零黄金特化分支；保留区目录物理锁死，未获准前零读取。

---

### 2026-12-16 试点实测检查点

黄金 5 分钟的原生 Tick 导出、标记诊断、无损归档和 Parquet 时间切片已在本机验证，**这不是下面六环节的整体验收**。本机隔离提交 `b10f8ed` 已把 1 分钟 Parquet 窗口接入 Java 回放，623 条与旧 CSV 逐笔一致，报告仍为「实盘验收：未验证」。未生成正式 TRAIN 证明，也未得出收益结论。下一步补多品种和受控回放接入，再用独立终端分批扩样；不要在运行策略的 MT5 实例中一次导出长区间。原始归档长期保留，Parquet 按需生成；容量估算应按券商与品种分别测量。详见 [最新待办](08-AlphaRsiX-P0差距与验收跟踪.md#2026-12-16-最新状态) 和 [验收证据](../alpha-p0-acceptance.md#2026-12-16-主分支交付与黄金五分钟样本验证)。

## 5. 未来零改造扩展对照表

完成 P0-1 泛化后，后续扩展新对象时**核心引擎（`common / engine / indicator`）一行不改**：

| 扩展场景 | 只需新增的配置 / 插件 | 复用的通用机制 |
|---|---|---|
| **新增 USD 计价外汇/贵金属**（`XAGUSD`、`EURUSD`、`GBPUSD`） | Plan 中追加 symbol + 对应 `CSV/JSON` | 计价币同 USD，零汇率依赖，全链路直接复用 |
| **新增非 USD 计价交叉盘**（`USDJPY`、`GBPJPY`、`USDCAD`） | Plan 中配置 `fxPairs` + 提供对应历史汇率文件 | `AlphaSettlement` 按 `quoteCurrency != accountCurrency` 自动折算 |
| **新增加密现货**（`BTCUSDT`、`ETHUSDT`） | 注册 `UTC_00` 7×24 日历、`CRYPTO_SPOT` 规格与 `BPS_OF_NOTIONAL` 费用配置 | 通用非 6 字母符号、可插拔 `FeeModel`、无休市日切 |
| **新增期货 / 股票 / ETF**（`AU2606`、`MES`、`AAPL`） | 注册交易所时段/夜盘日历、合约乘数与换月/除权适配器 | 版本化 `InstrumentCatalog`、市场能力等级 `L0～L4` 独立验收 |
