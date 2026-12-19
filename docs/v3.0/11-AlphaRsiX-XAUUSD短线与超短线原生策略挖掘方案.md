# AlphaRsiX XAUUSD 短线与超短线原生策略挖掘优化方案

[文档索引](README.md) · [06 盈利因子研究方案](06-AlphaRsiX-盈利因子研究方案.md) · [07 数据准入与实验预登记](07-AlphaRsiX-数据准入与实验预登记.md) · [08 P0 差距跟踪](08-AlphaRsiX-P0差距与验收跟踪.md) · [09 受控自进化方案](09-AlphaRsiX-受控自进化研究与自适应策略方案.md) · [10 XAUUSD 先行方案](10-AlphaRsiX-XAUUSD单品种先行与多市场扩展实施方案.md)

> **历史归档（2026-12-19 已退场）**：本方案对应的微结构事件采样器（`MicroEventSampler`/`MicroTableExporter`）与四元组挖掘脚本（`alpharsix-research/` 下的 `strategy_miner.py`、`slippage_calibrator.py`、`sweep_validation.py`）已于 `b645107` 移除。本文保留作短线/超短线原生策略研究的方法论参考；当前离线策略归因与自进化请见 [18–21 α-Rsi 文档](18-AlphaRsiX-AlphaRsi自进化总体架构与Phase1规格说明书.md)。
>
> 2026-12-16 · 盈利导向短线/超短线原生策略挖掘架构规范（历史参考）。本方案严格遵守 [生效规格 v2.2](../phase1-requirements-design.md) 与 [AGENTS.md](../../AGENTS.md) 全部工程红线：零未来函数、编译期内核隔离、物理保留区隔离、严禁远程下单与严禁解除 `HALT`。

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

## 4. 扫损收回原型与开发验证

**事件假设。** 报价中间价突破最近 15 根已收盘 M1 的极值并超出 0.10 ATR 时，固定极值、突破方向和时刻。随后 60 秒内首次回到同侧参考位才产生 `RECLAIM_HIGH` 或 `RECLAIM_LOW`。一次突破最多生成一次收回，单个品种同时跟踪一侧，超时从首次突破起算，行情断档、预热或 HALT 清空状态。宽表记录突破时刻、固定参考位与最大偏离价。收回优先于同笔 Tick 的其他采样，为每个源序号保留一个决策。该观测假设描述报价反转，止损单成交需要独立的成交证据。

**对照。** 主对照保留同一收回事件并应用相同点差上限、延迟和退出规则。候选再加 Tick 速率与同向 10 秒报价失衡过滤。在每折训练窗口从 0.25 和 0.40 两个预先固定的报价失衡下限中选择，比较压力成本下每个主对照机会的净收益增量，并保留绝对正净期望与最低训练样本门槛。辅助对照用 30 秒中间价变动与最近 10 秒报价失衡反向的普通报价事件，共用候选的过滤及执行延迟。它提供整段行情的敏感度检验，与主对照的逐事件归因各有用途。旧 EA 只接受事先冻结且声明同源、同时段和同成本口径的复跑制品。

**执行与成本。** 入场从确认后按计划延迟搜寻第一笔报价，多头 Ask 入 Bid 出。`SCALP_ASYM` 区分退出触发和成交时刻，模拟退出也应用同一延迟。报告分别列出无额外滑点、常态和压力三档净收益、可承受的额外往返成本、未成交与缺失标签原因。不同延迟可用冻结后的不同 `delayMs` 重新导出并比较。真实 TRAIN 校准通过 `tools/research_cli.py slippage-calibrator --venue VENUE --broker-symbol SYMBOL` 按成交日志的 `symbol` 字段保留精确合约。校准场所和合约须与签名分区一致，pip 单位须与品种规格一致，成交观测须早于第一折训练。校准器默认至少 30 笔才形成分位数估计，稀疏时段回退全局，整体稀疏时使用品种配置。报价来源、请求价和样本代表性仍需独立核验。

**样本外与证据。** 每折只用较早区间选规则，在评分前写入冻结摘要。开发验证窗口互不重叠，清除边界和晚到标签。无规则的折按候选不交易计入统一日历。主比较按 UTC 交易日计算候选与对照的已模拟成交净收益差，计入零交易日，以连续 5 个交易日为块给出探索性区间，至少需要 10 个有交易的块。覆盖率和缺失结算须与收益一起审阅。正式门槛和功效仍须在合规真实 TRAIN 上预登记，随后由独立验证方执行一次盲测。

```bash
uv run --project alpharsix-research --frozen python alpharsix-research/tools/research_cli.py strategy-miner materialize /path/to/java-micro /path/to/new-parquet
uv run --project alpharsix-research --frozen python alpharsix-research/tools/research_cli.py sweep-validation /path/to/new-parquet /path/to/fold-plan.json /path/to/new-result
```

宽表须由带 `first-full-reclaim-v2` 标记的 Java 导出重新生成。`fold-plan.json` 采用 `{"schema":1,"folds":[...]}`，预登记 2 至 12 折。每折包含 `train_start_ms`、`train_end_ms`、`test_start_ms`、`test_end_ms` 四个 UTC 毫秒字段，区间左闭右开。`fold_ledger.jsonl` 保存规则与选择依据，`report.json` 保存开发对照及逐道筛选的样本数。无冻结规则的折以默认门槛统计筛选样本，候选实际信号仍为零。可用 `--ea-baseline FILE --ea-sha256 HEX` 提交既有 EA 的可比性声明。

此入口只读开发 TRAIN 或合成数据，产物用于研究对照，不能标记独立盲测通过、执行真实订单、自动调仓或发布策略。报价来源、真实成本及后续模拟盘须分开验收。
