# AlphaRsiX XAUUSD 短线与超短线原生策略挖掘优化方案

[文档索引](README.md) · [06 盈利因子研究方案](06-AlphaRsiX-盈利因子研究方案.md) · [07 数据准入与实验预登记](07-AlphaRsiX-数据准入与实验预登记.md) · [08 P0 差距跟踪](08-AlphaRsiX-P0差距与验收跟踪.md) · [09 受控自进化方案](09-AlphaRsiX-受控自进化研究与自适应策略方案.md) · [10 XAUUSD 先行方案](10-AlphaRsiX-XAUUSD单品种先行与多市场扩展实施方案.md)

> 2026-12-16 · 盈利导向短线/超短线原生策略挖掘架构规范（适用于本机 MT5 真实 `XAUUSD` 双边 Tick，并天然兼容多品种配置驱动扩展）。
> 本方案严格遵守 [生效规格 v2.2](../phase1-requirements-design.md) 与 [AGENTS.md](../../AGENTS.md) 全部工程红线：零未来函数、编译期内核隔离、物理保留区隔离、严禁远程下单与严禁解除 `HALT`。

---

## 1. 第一性原理与问题定位

### 1.1 为什么聚焦“MT5 真实 Tick + XAUUSD + 短线/超短线”
交易盈利服从单一底层恒等式与复利增长定律：

$$\mathbb{E}[\text{Net PnL}] = N \cdot \Big(\text{Edge}_{\text{gross}}(\tau) - C(\text{Spread}, \text{Slippage}, \text{Fee})\Big) \times \Phi(\text{Exit}, \text{Sizing}), \qquad g \approx \mu - \frac{1}{2}\sigma^2$$

在 MT5 零售环境中聚焦 `XAUUSD` 日内短线（5m～60m）与超短线（30s～5m），具备三项天然优势：
1. **高波动/点差比**：`XAUUSD` M1 ATR（8～25 pips）与 M5 ATR（20～60 pips）相对 ECN 原始点差（1～2 pips）比值达 15～30 倍，且日内平仓**零隔夜融资拖累（Swap = 0）**。
2. **微结构同源对齐**：直接使用目标 MT5 经纪商导出的真实历史双边 Tick，点差分布、报价密度与实盘成交环境 1:1 匹配。
3. **高样本量与已有策略锚点**：短线高周转加速统计收敛；同时利用已有可盈利策略的实盘成交记录校准券商真实滑点分布，并将“与现有盈利策略低相关”直接写入新原生策略的适应度目标，拉升组合夏普。

### 1.2 原有 M5 研究链路的 4 处短线瓶颈
1. **采样过粗与微结构丢弃**：`BaseFeatureSampler` 仅在 M5 收盘采样，平均滞后 150 秒，且未导出 `MicroFeatureSnapshot` 已计算的 `spreadRatio / microRatio / deltaMid30s / pullback30s / pos3m / flipRate120s / tickRateZ / bocpdProb`。
2. **缺乏真实 Tick 级微结构特征**：Bar 级估算订单流无法刻画真实 Bid/Ask 报价推力、单位 Tick 吸收效率与扫损收回。
3. **标签局限于市价吃单 + 固定时间平仓**：原 `M5x3` 固定退出会切断趋势右尾，且未覆盖非对称追踪止损与穿透式限价回踩挂单。
4. **挖掘器局限于单因子网格**：原 `evolve.py` 仅扫描 `ADX_GRID` 测条件收益，未建模完整的短线策略四元组与参数邻域平滑性。

---

## 2. 五大工程优化设计

### 2.1 纯核心微结构双轨采样器（`MicroEventSampler`）
* **编译边界**：位于 `alpharsix/backtest/src/main/java/com/quant/alpharsix/backtest/research/MicroEventSampler.java`，纳入 `check_sdk.sh` 与 `check_contracts.py` 强制校验——**仅依赖 `common + engine + indicator` 核心 JAR**，严禁引用结算、标签或 IO 模块，必须通过 `N >= 5000` 前缀不变性测试。
* **双轨触发时钟**：
  1. **M1 收盘轨**（`M1_CLOSE`）：每根已闭合 M1 输出全精度宽表行，支撑 5m～60m 日内短线；
  2. **微结构事件轨**（冷却防重 10s）：在 `onTick()` 捕捉 `SWEEP_HIGH`、`SWEEP_LOW`（刺破滚动 15m/30m 高低点或收盘前关键位）、`TICK_SHOCK`（`tickRateZ` 脉冲）、`SPREAD_RECOVER`（点差峰后收敛）、`SQUEEZE_BREAK`（布林压缩首次破位）。
* **新增原生微结构特征**（零装箱原始环形缓冲严格因果计算）：
  * 全量暴露 `DefaultMultiTimeframeEngine.currentMicroFeatures()` 字段；
  * **报价推力失衡（`quote_imbalance_3s / 10s / 30s`）**：窗口内 Ask 上移/Bid 下移净比例；
  * **吸收效率比（`absorption_ratio_10s / 30s`）**：$|\Delta\text{Mid}| / (N_{\text{ticks}} \cdot \text{ATR}_{1m})$，区分真突破与流动性墙吸收；
  * **点差-波动成本比（`spread_to_atr1m`、`spread_slope_30s`）**：短线开仓费效比硬门控；
  * **流动性扫损与盘口锚**：`dist_high15m_atr / dist_low15m_atr`、`sweep_reclaim_ratio`、`utc_hour / utc_minute / session_code`、`adr_usage_ratio`。

### 2.2 短线预物化标签与真实撮合器（`MicroTableExporter`）
保持 `BaseTableExporter` 零破坏兼容（旧 `alpha-001.yaml` 逐字节不变），新增 `MicroTableExporter` 一次性导出 `micro_features.jsonl`、`micro_labels.jsonl` 与 `micro_manifest.json`（`kind = MICRO_WIDE_TABLES`）：
1. **入场纯度路径标签（`S30 / S60 / S180 / S300 / M15 / M30 / M60`）**：基于 `quotes.bin` 逐跳计算 `mfe_atr`、`mae_atr`、`time_to_mfe_ms`、`time_to_mae_ms`、双边可执行三档净基点（`zero_bps / normal_bps / stress_bps`），用于计算入场优势比：
   $$\text{E-Ratio}(k) = \frac{\text{Mean}(\text{MFE}_k / \text{ATR})}{\text{Mean}(\text{MAE}_k / \text{ATR})}$$
2. **非对称市价退出模板**：
   * `SCALP_ASYM`：`SL = 0.8 ATR`、浮盈 `0.7 ATR` 移保本、`0.6 ATR` 追踪止损、5 分钟时间止损；
   * `INTRADAY_TRAIL`：`SL = 1.0 ATR`、浮盈 `0.8 ATR` 移保本、`0.7 ATR` 追踪止损、30 分钟时间止损；
   * `MEANREV_QUICK`：`SL = 1.0 ATR`、`TP = 1.2 ATR`、10 分钟时间止损。
3. **穿透式限价回踩撮合（`LIMIT_PULLBACK_15S / LIMIT_PULLBACK_60S`）**：
   * 信号后按回踩价（$P_{\text{ref}} - d \cdot 0.20 \cdot \text{ATR}$）挂限价单，等待 15s / 60s；
   * **严守反美化原则**：必须真实 Tick 严格穿透挂单价 $\ge \text{priceEpsilon}$ 才判成交（自动纳入逆向选择，未触达标 `UNFILLED`），成交后按非对称止损止盈/时间止损结算。
4. **实盘摩擦校准（`slippage_calibrator.py`）**：支持读取现有盈利策略的 MT5 实盘 Deal 记录，按亚/欧/美时段输出真实滑点分位（`NORMAL` / `STRESS`）与基准逐日收益序列，直接反哺挖掘器。

### 2.3 四元组原生策略挖掘机（`strategy_miner.py`）
将离线搜索从单因子检验升级为低自由度四元组（独立参数 $\le 4$ 个）：

$$\text{Strategy} = \langle \text{Trigger},\ \text{Context Filter},\ \text{Order Type},\ \text{Exit Policy} \rangle$$

* **4 个正交原生原型族**：
  1. `sweep_reversal`（流动性扫损收回反转，超短线 1～10m）；
  2. `absorption_breakout`（低点差压缩 + 高效率报价推力破位，超短线 1～5m）；
  3. `session_breakout`（欧/美盘流动性切换突破 + 大周期顺势，短线 10～60m）；
  4. `micro_exhaustion`（非 `HALT` 极端微观偏离 + 推价衰减回归，超短线 2～15m）。
* **4 道反过拟合硬门禁**：
  1. **因果与入场纯度**：复用 `factor_harness.py` AST 静态安检 + 3 切点未来扰动自检 + `E-Ratio` 门槛；
  2. **参数邻域平滑度**：对独立数值参数施加 $\pm 15\%$ 扰动，检查邻域平均与最差表现，剔除过拟合孤岛；
  3. **抗极端日 + 滚动 Walk-Forward**：在 `STRESS` 滑点下，剔除盈利最高的 5% 交易日（或 Top 3 交易）后仍须为正期望；
  4. **与现有盈利策略正交惩罚**：综合评分显式惩罚与现有策略的正相关性 $\rho_{\text{existing}}$，优先产出提升组合夏普的互补引擎，全量记入只追加 `trials_log.jsonl`。

### 2.4 执行闭环：MQL5 毫秒级原生 EA + MT5 控制协议 v3 只读风控包
* **严守红线**：通过一次性 Holdout 盲测的原生策略固化为本机独立 MQL5 EA（独立 Magic Number）在 MT5 `OnTick()` 实现毫秒级执行，**绝不通过 HTTP 远程下单**。
* **协议 v3 增量兼容（`MR3`）**：
  * 保持 `X-MT5-Control-Protocol: 2`（`MR2|...|END`）100% 向后兼容；
  * 新增 `X-MT5-Control-Protocol: 3`（`MR3|controlId|cfgVer|ttl|globalCode|count|magic=mode:riskBps:dirBias;...|END`），在同一原子租约代际（`MR_BRIDGE_COMMIT_V2`）内同步：
    * `MR_MODE_<Magic>`（`0=OFF / 1=PAUSE_NEW / 2=ON`）；
    * `MR_RISK_MULT_<Magic>`（`0.00 ~ 1.50`，由波动率目标与日内回撤动态缩放；非 `ON` 或租约过期强制返回 `0.0`）；
    * `MR_DIR_BIAS_<Magic>`（`0=BOTH / 1=LONG_ONLY / 2=SHORT_ONLY`，由指定参考周期状态推导，用于硬阻断逆大周期开仓）。
  * 业务 EA 通过 [AlpharsixSwitchClient.mqh](../../scripts/mql5/AlpharsixSwitchClient.mqh) 新增只读函数 `AlpharsixGetRiskMultiplier()` 与 `AlpharsixIsDirectionAllowed()` 安全消费。

---

## 3. 验收标准与运行命令

1. **静态契约与纯核心隔离**：`check_contracts.py` 与 `check_sdk.sh` 同时校验 `AlphaSampler`、`BaseFeatureSampler` 与 `MicroEventSampler` 仅依赖 `common + engine + indicator`。
2. **Java 单元测试**：`MicroTableExporterTest` 验证 `MicroEventSampler` `N >= 5000` 前缀不变性、双次导出逐字节一致、穿透式 Limit 撮合反美化反例、非对称追踪止损精度及 `HALT/GAP/MARKET_CLOSED` 排除；`Mt5StrategyControlTest` 验证 `MR3` 风险乘数、方向偏置与降级归零。
3. **Python 单元测试**：`test_strategy_miner.py` 验证 `HOLDOUT` 防火墙、因果泄露拦截、`E-Ratio` 门控、邻域平滑性检验、Top-5% 极端日剔除、正交相关性惩罚及 `slippage_calibrator.py` 滑点校准。
4. **实盘前必经门禁**：任何在合成数据上跑出的结果均强制标记 `INSUFFICIENT_EVIDENCE`，仅在导入真实 MT5 `XAUUSD` 双边 Tick 完成 Walk-Forward 与一次性 Holdout 盲测后，方可编译独立 MQL5 EA 进行 0.01 手 30 天实盘滑点偏差（Implementation Shortfall）验证。

## 4. 首轮实施：只做扫损收回原型

本次实施补充：
- 三个 TRAIN 导出入口共用签名登记。正式分区必须显式声明合约类型；CFD 必须保留 `XAUUSD.s` 等准确券商品种。未签入 SHA-256 的 H1/H4/D1 预热不加载。成交校准为缺失或已提供但未独立核验，不能仅根据报价推定真实成交。
- 原有四族 `mine` 保留用于探索，其分段稳定性不等于样本外。首轮只使用 `sweep_validation.py`：用每折较早区间在两个预先固定的过滤阈值中选一个并冻结；随后才评分较晚且不重叠的开发区间。剔除靠近边界或直到边界后才可得的标签。
- 同一事件和退出逻辑的未过滤版本是结构对照，不是现有 EA。没有同源、同区间、同成本口径并预先固定 SHA-256 的旧 EA 复跑制品时，报告标记旧 EA 缺失，不计算对比结论。

```bash
python strategy_miner.py materialize /path/to/java-micro /path/to/new-parquet
python sweep_validation.py /path/to/new-parquet /path/to/fold-plan.json /path/to/new-result
```

`fold-plan.json` 采用 `{"schema":1,"folds":[...]}`。预登记 2 至 12 折，每折四个 UTC 毫秒字段：`train_start_ms`、`train_end_ms`、`test_start_ms`、`test_end_ms`，时间为左闭右开；开发测试区间互不重叠。规则、审计摘要、选择依据写到 `fold_ledger.jsonl`，对照、净收益基点、回撤及剔除最强盈利日后的结果见 `report.json`。可选 `--ea-baseline FILE --ea-sha256 HEX`，报告仅说明输入声明的可比性，不代替独立核验。

此入口只读开发 TRAIN 或合成数据，产物用于研究对照，不能标记独立盲测通过、执行真实订单、自动调仓或发布策略。报价来源、真实成本及后续模拟盘须分开验收。

### 导入现有 EA 的离线对照

只接受离线 Tester 的已归一化闭合交易，不接受 MT5 实盘对账单，也不从成交价猜测压力滑点。正常和压力结果须基于同一笔闭合交易，费用均已计入；若压力重跑改变成交路径，不能填入同一行。部分成交需先聚合为同口径的闭合交易，无法配对或有重叠的产物应单独评估。

1. 用 `python freeze_ea_baseline.py describe PARQUET FOLDS.json` 取得分类、研究品种、数据摘要、成本证据摘要和各开发测试区间。提交对照的操作员须核对 Tester 使用的是相同来源、时段和成本口径；这条命令不会运行 Tester 或证明二者相同。
2. 归一化 UTF-8 CSV 表头为 `entry_ms,exit_ms,entry_notional_usd,normal_net_usd,stress_net_usd`。时间为 UTC 毫秒，金额为 USD；名义金额是开仓时的总敞口，不是保证金或余额。收益基点等于净 USD / 开仓名义 USD × 10,000。每笔交易必须完全位于同一个预先声明的开发测试区间内。
3. 制作来源清单：沿用 `describe` 的字段，并补上 `schema: 1`、`source_kind: "OFFLINE_TESTER_NORMALIZED"`、`ea_sha256`、`settings_sha256`、`source_report_sha256` 和 `deals_csv_sha256`。用 `python freeze_ea_baseline.py freeze PARQUET FOLDS.json SOURCE.json SOURCE_SHA256 DEALS.csv NEW_BASELINE.json` 写入新的对照文件，记下工具返回的 SHA-256。
4. 将文件和摘要传给 `sweep_validation.py --ea-baseline ... --ea-sha256 ...`。报告仍明确显示“冻结输入声明，尚未独立验证”，不是盲测或实盘验收。没有真实的同口径 Tester 产物时，不用结构对照冒充原 EA。

### 直接接入 MT5 Strategy Tester 的 HTML

`mt5_tester_baseline.py` 支持英文、USD 计价的离线单品种 Tester HTML，允许 UTF-8 或带 BOM 的 UTF-16。每个开发测试折需提供正常与压力两份单次回测报告，逐笔的开平仓时间、方向和手数必须一致。只支持单持仓、完整平仓；拒绝部分平仓、反手一笔、多持仓重叠、非 USD 报告和不在折内的成交。若压力条件改变了成交路径，应另做实验，不拼成同一笔。一个报告对只能覆盖同一个固定服务器 UTC 偏移，不能跨夏令时切换。

1. 先执行上面的 `freeze_ea_baseline.py describe`。将输出字段原样放进 Tester 清单，并补 `schema: 1`、`kind: "OFFLINE_TESTER_HTML_PAIRS"`、`account_currency: "USD"`、精确的 `broker_symbol`、从已核实合约规格取得的 `contract_units_per_lot`（十进制字符串）、`ea_sha256` 和 `settings_sha256`。按测试折顺序提供 `pairs`，每组包含 `window`、`offset_minutes`、`normal_file`、`normal_sha256`、`stress_file`、`stress_sha256`。文件名是报告目录内的简单文件名，不是路径。
2. 运行 `python mt5_tester_baseline.py PARQUET FOLDS.json TESTER.json TESTER_SHA256 REPORT_DIR NEW_OUTPUT_DIR`。输出 `normalized_deals.csv`、`normalized_replay.json` 和后者的 SHA-256。正常及压力净额分别使用报告的 Profit、Swap、Commission 和存在的 Fee；用正常成交的入场名义金额作为同一笔的分母。
3. 将上述输出交给 `freeze_ea_baseline.py freeze`。HTML 和清单本身只能证明作业提供了这些字节；还需独立核验报价来源、手续费和压力设定，不能据此放开 HOLDOUT 或实盘路由。

### 券商滑点证据与合成盲测交接

券商滑点只在有独立渠道预先固定报价/成本文件 SHA-256，且文件与签名 TRAIN 登记的券商、行情源、合约、规格和计划一致时，才可标为 `PINNED_SCOPE_MATCHED`。严格模式以 `ALPHARSIX_BROKER_COST_SHA256` 固定摘要，并支持显式使用 `--require-pinned-costs`；报告需提供 `--slippage-calibration` 文件、覆盖研究窗口的记录和有效时段样本。此状态仅说明滑点证据内容和范围吻合，不等于独立验真，也不证明佣金、隔夜费或真实成交质量。未固定的成本仍只能做未核验的开发研究。

`synthetic_blind_handoff.py` 只验合成盲测授权与领取机制：用 `init-fixture-ledger` 初始化一次本地测试账本，由测试授权方签署匹配的报告、冻结记录、成本、代码和不重叠的合成保留段摘要，再用 `preflight` 检查、`claim` 单次领取。可用 `--help` 查看参数。回执是 `NOT_EVALUATED`，不是盲测结论。此工具没有真实保留数据路径，也不执行策略；正式盲测仍须接入数据库的一次性消费门禁、受限只读挂载和独立执行器。

严格滑点文件最小字段：`schema: 1`、`kind: "BROKER_SLIPPAGE"`、`symbol: "XAUUSD"`、`broker_symbol`、`venue`、`quote_source`、`instrument_type: "CFD"`、`time_basis: "UTC"`、`spec_sha256`、`plan_sha256`、`execution_evidence_sha256`、`sample_start_ms`、`sample_end_ms`、`coverage_start_ms`、`coverage_end_ms` 和 `sessions`。每个用到的成交时段必须有独立样本，时段记录含 `source: "EMPIRICAL"`、`samples >= 5`、`normal_pips`、`stress_pips`，不接受全局回退。样本段不得晚于 TRAIN 开始，应用段必须覆盖整个 TRAIN。严格成本与 Tester 适配目前仅验收 USD 口径，USDx 等未核对口径不自动视为等同。

格式复核：已用 MQL5 官网文章《Analyzing trading results using HTML reports》附带的公开 Tester 示例核对旧版英文表头。兼容 `Trade` / `Profit Column` 别名及空格分组数字；遇到该布局的汇总行，必须与成交行的佣金、隔夜费、收益和末余额对账。示例含 `in/out` 反手成交，仍拒绝生成配对基准，不将其误拆成普通开平两笔。该复核不代表用户的 XAUUSD 报告或实际 EA 已验收。

### 独立验证进程：正式盲测代码入口（默认关闭）

合成夹具的一次性 SQLite 账本仅用于测试，不是正式数据库账本。正式代码使用独立进程，复用 PostgreSQL 已有 `BLIND` 队列、`VALIDATOR` 资格和全局保留区区间消费门禁，不新增 HTTP 入口。

1. `make_frozen_blind_plan.py DEV_REPORT DEV_LEDGER FREEZE_SHA HOLDOUT_DATASET_SHA HOLDOUT_COST_SHA START_MS END_MS PLAN.json` 从确切 TRAIN 开发冻结记录生成计划。保留区范围必须晚于所有开发样本外区间；最后三个身份字段由独立登记方提供，不由训练进程读取保留数据获知。程序只访问开发报告和开发账本。
2. 独立登记方在数据库注册 `HOLDOUT`、批准 XAUUSD 实验并排队，其数据/计划摘要必须分别和清单一致。另准备仅私下固定的批准文档 `{schema:1,kind:"BLIND_FROZEN_SWEEP_APPROVAL",workspace,task,plan_sha256,input_sha256}`，将文档 SHA-256 独立分发给执行器。文件哈希与独立登记共同约束使用范围，不替代权限。
3. 独立 Linux 执行进程需设置 `ALPHARSIX_BLIND_EXECUTION_ENABLED=true`、`ALPHARSIX_BLIND_APPROVAL_SHA256`、`ALPHARSIX_BLIND_VALIDATOR_FINGERPRINT`、`ALPHARSIX_BLIND_JDBC_URL`、`ALPHARSIX_BLIND_DB_USER`、`ALPHARSIX_BLIND_DB_PASSWORD`、`ALPHARSIX_BLIND_JAVA` 和 `ALPHARSIX_BLIND_CLASSPATH`。数据库连接使用证书校验，服务角色仅授予 `ah.claim_bound_blind` 调用所需权限，不授予业务表访问。账号、信任根和凭证由独立运行环境注入，不写文件到仓库。
4. 执行 `python run_claimed_blind.py APPROVAL.json PLAN.json READONLY_PARTITION --custody-declaration CUSTODY.json --custody-signature CUSTODY.sig --custody-public-key CUSTODIAN.der`。先领取准确的数据库任务并提交，再检查只读挂载、材料精确摘要、冻结规则和已固定成本。错领回滚；领取后即占用区间，评分失败不得自动重试消费。在当前租约预算内仅输出私有汇总，不写行情、成交行或自动发布。保留区由独立保管方离线提供已物化的兼容只读 Parquet 分区，生产部署、保管方物化与结果核验/签发渠道并未启动。

已用一次性临时 PostgreSQL 验证 V2–V9 的错领回滚、正确领取一次、无制品和发布副作用；用完全生成的样本验证已领取回执到汇总评分，未读任何真实保留区。

### 独立签署盲测私有汇总

执行器添加 `--private-archive NEW_DIR` 时，Linux 新目录使用 0700 权限，文件使用 0600 权限，只保存经数据库确认的 `claim.json` 和 `private_review.json`。标准输出仅显示已归档状态，不显示收益指标。私有目录必须由独立执行方保管，不能同步到开发目录或公开日志。

1. 验证方在隔离环境检查批准记录及汇总后，设置独立分发的 `ALPHARSIX_BLIND_APPROVAL_SHA256` 和 `ALPHARSIX_BLIND_REVIEWER_ID`。运行 `python verify_blind_attestation.py prepare private_review.json claim.json attestation.json REVIEWED_PRIVATE_ONLY`；拒绝时使用 `REJECTED_PRIVATE_ONLY`。程序保存待签文档，不读取签名私钥或原始盲区。
2. 验证方在密钥环境用 Ed25519 对 ASCII 域 `AlphaRsiX/PRIVATE-BLIND-AGGREGATE-REVIEW/v1` 加一个换行、再拼接原始 `attestation.json` 字节签署，保存 64 字节分离签名。接收方从独立通道固定 DER 公钥摘要 `ALPHARSIX_BLIND_REVIEWER_KEY_SHA256`，再执行 `python verify_blind_attestation.py verify private_review.json claim.json attestation.json attestation.sig reviewer.der`。
3. 验签绑定批准、领取、数据、规则、成本和原始汇总字节，只返回签署状态和摘要。它不代替正式的发布审批，也不表示策略盈利、可实盘或签名人独立复跑过策略。测试只用生成的数据和临时密钥；未配置生产签名人，未开启数据库或公开结果发布。

### 独立保管方登记与 V10 领取绑定

`register_blind_custody.py PARTITION FAMILY_UUID CUSTODIAN SOURCE_PROOF_SHA256 NEW_CUSTODY.json` 在独立保管环境核对已物化分区的确切三文件摘要、时间范围与成本证据，只生成清单，不改写分区、不把 TRAIN 或 SYNTHETIC 改标真实盲区。正式模式需 `ALPHARSIX_BLIND_CUSTODY_ENABLED=true` 以及只读 Linux 挂载；`--synthetic-fixture` 只用于明确标记的测试夹具，不能通过正式执行入口。

由保管方用 Ed25519 签署 ASCII 域 `AlphaRsiX/BLIND-PARTITION-CUSTODY/v1` 加一个换行，再拼接原始登记 JSON。执行器使用独立分发的 `ALPHARSIX_BLIND_CUSTODIAN_ID` 与 `ALPHARSIX_BLIND_CUSTODIAN_KEY_SHA256`，并在上节命令追加 `--custody-declaration CUSTODY.json --custody-signature CUSTODY.sig --custody-public-key CUSTODIAN.der`。签名或计划范围不符时不会请求数据库领取。

应用 V10 后，低权限私有执行角色只授予 `ah.claim_bound_blind(text,uuid,uuid,uuid,bigint,bigint,text,text)` 所需权限，不给业务表读取或通用领取权限。数据库在同一事务内核对保留区家族、实际登记的 UTC 范围、任务与计划摘要；任何不符均回滚，避免消耗登记错的保留区。全局家族 ID 必须由保管方统一登记，禁止按策略或运行重复创建家族。登记工具校验的是已物化制品；没有实现从原始券商 Tick 自动生成真实 HOLDOUT，也没有在生产库应用迁移。

### 原始 Tick 到盲测只读制品（保管方专用）

1. 在独立 Linux 保管环境准备只读原始目录：`XAUUSD.csv`（原始双边报价）、`XAUUSD.holdout.json` 和分离签名 `XAUUSD.holdout.json.sig`。登记签署域为 ASCII `AlphaRsiX/PRIVATE-HOLDOUT-TICK/v1` 加一个换行，后接原始 JSON 字节。登记必须写明 `schema:1`、`kind:"ORIGINAL_BID_ASK"`、`split:"HOLDOUT"`、`origin:"BROKER_NATIVE"`、内部品种 `XAUUSD` 与准确的 `broker_symbol`、`venue`、`source`、`license`、`clock`、`calendar`、`instrument_type:"CFD"`、UTC 起止及 `development_end_ms`，以及原始字节 `sha256`、`spec_sha256`、`plan_sha256`、`engine_sha256`、`cost_sha256`、`frozen_strategy_sha256`。训练签发与保管签发必须是不同密钥，并从输入外的可信路径固定公钥。
2. 设定 `ALPHARSIX_PRIVATE_HOLDOUT_EXPORT_ENABLED=true`、独占 0700 目录 `ALPHARSIX_PRIVATE_HOLDOUT_ROOT`、`ALPHARSIX_HOLDOUT_CUSTODIAN_PUBLIC_KEY`、`ALPHARSIX_HOLDOUT_CUSTODIAN_KEY_SHA256`、`ALPHARSIX_HOLDOUT_TRAIN_KEY_SHA256`、`ALPHARSIX_HOLDOUT_FROZEN_STRATEGY_SHA256` 及 `ALPHARSIX_BROKER_COST_SHA256`。使用 Java 25 运行 `com.quant.alpharsix.backtest.research.PrivateHoldoutMicroExporter CONFIG MICRO_PLAN COSTS RAW_READONLY NEW_OUTPUT_BASENAME`，生成私有微结构 JSONL。单次最多 128 MiB 原始数据、50 万 Tick、8 天，不读外部预热文件；样本不足或窗口不完整不应解释为策略达标。
3. 独立复核导出清单并固定其 SHA-256，将中间输出挂为只读，在保管进程设置 `ALPHARSIX_BLIND_MATERIALIZE_ENABLED=true`，执行 `python materialize_blind_partition.py PRIVATE_EXPORT NEW_PARTITION MANIFEST_SHA256`。只保留评分需要的列和两个预注册标签周期，逐块写入、核对输入完整摘要，最后才写完整性标记。把原始登记摘要作为上节 `SOURCE_PROOF_SHA256`，登记得到的制品摘要再进入 V10 领取，不能把开发、合成或不合规输入改标成真实盲测数据。Java 和 Python 的实际运行入口默认关闭，不使用开发报告目录或实盘终端。
