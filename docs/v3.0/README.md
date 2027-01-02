# AlphaRsiX v3.0 文档索引

**现有系统包含行情研判、多周期评估回测、MT5 工作台、α-Rsi 离线策略自进化工作台和运维监控。** `alpharsix` 与 `alpharsix-web` 提供主应用，`alpharsix-rsi-agent` 是可选的本机 α-Rsi 离线协处理器。

> **架构精简说明（2026-12-19 / 2026-12-20）**：原独立盈利因子研究工程（`alpharsix-research/`）、Java `backtest/research` 采样/结算包、控制面 `/research` 与对话研究接口，以及 `server/src/main/resources/research/` 迁移脚本已于 `b645107` 退场移除。离线策略研究现已收敛至 `α-Rsi` 工作台体系（见 18–22 号文档）；06–13 号文档及早期 P0 隔离研究记录统一保留作**历史归档参考**，不再对应当前仓库代码入口。

## 现行系统与演进文档

| 需要回答的问题 | 阅读入口 | 如何使用 | 当前状态 |
|---|---|---|---|
| 项目做什么，核心边界与演进方向 | [01 产品需求规格说明书](01-AlphaRsiX-产品需求规格说明书.md) | 核对核心产品范围与安全边界 | 以 v2.2 生效规格及 AGENTS.md 为准；旧独立因子研究需求已退场 |
| 模块如何依赖和部署 | [02 技术架构设计说明书](02-AlphaRsiX-技术架构设计说明书.md) | 了解模块化单体、缓存、数据与部署拓扑 | ✅ 基线已落地（旧 `alpharsix-research` 已退场，新增 `alpharsix-rsi-agent`） |
| 字段、表、迁移与事务如何约定 | [03 数据库与表字段设计说明书](03-AlphaRsiX-数据库与表字段设计说明书.md) | §2 为 V1 八表基线，增量迁移见 `db/migration/`（V2～V13） | ✅ 普通库 V1～V13 迁移脚本已落地（原 `resources/research/` 已退场，α-Rsi V7～V13 见 21、23 与 25；V13 待 PG 实测） |
| 实施顺序、工作包与验收标准 | [04 项目实施与验收方案](04-AlphaRsiX-项目实施与验收方案.md) | 查阅阶段划分、回退纪律与验收边界 | ⚠️ 部分已转为历史记录（旧因子研究工作包已退场） |
| 代码现在在哪里，改动从哪进入 | [05 工程目录与重构边界](05-AlphaRsiX-工程目录与重构边界.md) | 当前目录、源码归属、改动入口与验证命令 | ✅ 主干结构已对齐（α-Rsi 服务与 Sidecar 拆分解耦见 22 与 `AGENTS.md`） |
| 当前验收进度、历史缺口与系统状态 | [08 P0 差距与验收跟踪](08-AlphaRsiX-P0差距与验收跟踪.md) | 查看最新架构精简同步与历史遗留项 | ⚠️ 持续更新（已同步退场与 α-Rsi 落地状态） |
| 如何判断行情断流、批次滞后和告警是否送达 | [14 行情链路监控](14-AlphaRsiX-行情链路监控.md) · [独立探活手册](../../scripts/monitoring/README.md) | 按品种核对来源、行情时钟和发布批次，区分浏览器加载、任务进展与通知投递 | ✅ 代码与定向离线验证已完成；独立探活默认关闭，真实通知与运行状态未验收 |
| 怎么订阅黄金资讯、保存设置并核对源状态 | [15 黄金资讯与新闻源](15-AlphaRsiX-黄金资讯与新闻源.md) | 中外免费源、预测市场、资讯配置、来源授权及重启恢复 | ✅ 代码与离线验证已完成；真源联调和商业授权需分别核实 |
| 怎么看黄金跨资产行情与快照发布排障 | [16 黄金跨资产参考与影子研究](16-AlphaRsiX-黄金跨资产参考与影子研究.md) | 实时只读快照口径、发布器部署与排障（离线影子 CLI 已随旧研究退场） | ✅ 图表与只读发布器已落地；真实源待验收 |
| 如何看黄金分时、长短周期与图表工具 | [17 黄金分时与多周期图表实施方案](17-AlphaRsiX-黄金分时与多周期图表实施方案.md) | 参考价、波动、收盘形态、绘图及量价资料准入 | ✅ 图表核心能力已落地；未核验原生报价或量时不显示对应指标 |
| 如何使用 α-Rsi 策略自进化工作台与协处理器 | [18 总体架构](18-AlphaRsiX-AlphaRsi自进化总体架构与Phase1规格说明书.md) · [19 Python 架构](19-AlphaRsiX-Python-AI-Harness工程架构设计说明书.md) · [20 页面设计](20-AlphaRsiX-AlphaRsi前端页面设计说明书.md) · [21 数据与接入](21-AlphaRsiX-AlphaRsi数据库表与字段补充设计说明书.md) | 从 `/alpha-rsi` 与 [协处理器运行指南](../../alpharsix-rsi-agent/README.md) 进入 | ✅ Phase 1–4、V7～V11 迁移、23 个无量纲因果因子、TRAIN-Only Purge 隔断、正交/区间/规则级 BH-FDR 挖掘、L2/L3 Stage-0 预筛去重、Stage D 动态因果检验、DSR 遥测，以及 2027-01-02 闭环防漏洞与寻优加固（`skipPlateau` 阻断、`BASELINE_ANCHOR` 基线锚点与 `GATE_NO_BASELINE_IMPROVEMENT`、漂移雷达 R 倍数对齐与 `DEMO/LIVE` 自动巡检、`ALPHA_RSI_HOLDOUT` 周期透传与自动核验、Anchored WFA IS 去重、Optuna 连续拒绝惩罚、`raw_fitness_score`、LLM 有界 `l1_param_targets` 及前端基线/缺快照可观测性）代码与离线测试已落地；独立真实 `HOLDOUT` 盲测、隔离 Portable MT5 全流程与 PG/生产验收待完成 |
| α-Rsi 全链路审查问题如何分批整改闭环 | [22 全链路整改与闭环实施方案](22-AlphaRsiX-AlphaRsi全链路整改与闭环实施方案.md) | 按 Batch 1（止血主干）→ Batch 2（真实闭环）→ Batch 3（量化与体验精修）落地并核对验证矩阵 | ✅ Batch 1–3、Sidecar/仓储/变异器解耦与共享因子 SSOT（`config/alpha-rsi-factors.yaml`）、V10–V11 基因遗传与在途派发持久化、TRAIN-Only BH-FDR 挖掘 + Stage-0/Stage D 闭环，以及 2027-01-02 P0/P1 防漏洞与全链路闭环收口（详见 §7）代码与离线测试已落地；PG 集成及隔离 Portable MT5/HOLDOUT/DEMO 真实验收待完成 |
| EA 策略如何按不可变版本组织参数、试验与跨战役历史 | [23 EA 策略版本管理与自进化隔离优化方案](23-AlphaRsiX-EA策略版本管理与自进化隔离优化方案.md) | 核对 Profile 原地覆盖风险，按 P0 → P3 分阶段冻结版本与战役、隔离旧证据、迁移及验收 | ✅ P0–P2 代码、V12 迁移、PG 集成测试与前端版本展示已落地；P3 真实历史数据与隔离 Tester 端到端验收待完成 |
| Python 自进化工程如何分阶段提升质量和回测效率 | [24 Python 自进化工程质量与性能实施方案](24-AlphaRsiX-Python自进化工程质量与性能实施方案.md) | P0 候选身份与真实闭环 → P1 编排/生成代码质量 → P2 实测性能与受控并发；AGY 实施，Codex 独立验收 | ✅ P0-A/P0-B/P0-C（2 轮真实 Portable MT5 `Model=4` 最小闭环与负例守卫）、P1-A/P1-B 及 P2（阶段耗时 Profiling、TRAIN_VALID 完整实验指纹缓存、`PortableWorkerPool` 1 vs 2 隔离实例实测加速比 `1.642x` / `97.0 → 159.4 trials/h` 且 KPI 逐位一致）均已落地实测；待长样本 `HOLDOUT`/`DEMO` 人工签发 |
| 如何做单策略多版本多周期选参研究与 AI 双模式找规律 | [25 多周期多参数与 AI 双模式自进化研究方案](25-AlphaRsiX-多周期多参数与AI双模式自进化研究方案.md) | 按 ①策略资产与选参 → ②数据归因与找规律 → ③自进化实验场 → ④盲测晋升与导出 → ⑤门禁与模型配置顺序操作 | ✅ 前端、Java、Python（`pytest`/`ruff`/`mypy`）、MT5 Agent 及 PostgreSQL 16 Flyway V13 实库迁移与 2 轮真实 Portable MT5 最小闭环均已通过；待长样本 `HOLDOUT` / `DEMO` 人工签发与 P2 并发提速 |
| 黄金高影响新闻事件三秒顺势试点如何验证 | [黄金事件三秒顺势研究试点](../news-event-momentum-pilot.md) · [独立 DEMO EA](../../scripts/mql5/AlphaRsiNewsDemo/README.md) | 离线 Tick/事件试点评估与隔离 DEMO 账户快照同步 | ✅ 离线试点脚本、隔离 DEMO EA（Portable MetaEditor `AlphaRsiNewsDemo.mq5` / `ListUsdHighImpactEvents.mq5` 全新 0 错编译）与 `demo_news_snapshot_sync.py` 实库 `DEMO/TRAIN` 入库幂等联调已通过；待独立模拟账户实盘事件样本统计验收 |

## 历史归档文档（旧盈利因子研究链路，已退场）

以下文档记录原独立盈利因子研究（`alpharsix-research` / `ALPHA-001` / `/research` 对话研究）的设计与历史验证，对应代码已从主分支移除，仅保留作方法论与历史决策参考：

| 历史文档 | 原主题 | 退场与替代说明 |
|---|---|---|
| [06 盈利因子研究方案](06-AlphaRsiX-盈利因子研究方案.md) | ALPHA-001 主假设、对照、结算与统计判定 | 🗄️ 历史归档（对应代码已移除） |
| [07 数据准入与实验预登记](07-AlphaRsiX-数据准入与实验预登记.md) | 数据准入清单、签名登记与盲测消耗设计 | 🗄️ 历史归档（`TRAIN → VALID → HOLDOUT` 隔离红线仍由 `AGENTS.md` 与 `18`–`19` 延续） |
| [09 受控自进化研究与自适应策略方案](09-AlphaRsiX-受控自进化研究与自适应策略方案.md) | 早期 RSI 双闭环与轻量化宽表方案 | 🗄️ 历史归档（策略自进化工程化已由 [18–22 α-Rsi 方案](18-AlphaRsiX-AlphaRsi自进化总体架构与Phase1规格说明书.md) 承接） |
| [10 XAUUSD 单品种先行与多市场扩展实施方案](10-AlphaRsiX-XAUUSD单品种先行与多市场扩展实施方案.md) | 旧研究链路 5 处硬编码泛化与 XAUUSD 试点 | 🗄️ 历史归档（对应旧研究链路已移除；通用引擎仍严禁写黄金特判） |
| [11 XAUUSD 短线与超短线原生策略挖掘方案](11-AlphaRsiX-XAUUSD短线与超短线原生策略挖掘方案.md) | 微结构事件采样、四元组挖掘机与滑点校准 | 🗄️ 历史归档（对应挖掘代码已移除） |
| [12 路线 A 实施方案](12-AlphaRsiX-路线A实施方案.md) | 旧多品种宽表、公式 DSL、组合及上下文 Copilot | 🗄️ 历史归档（研究侧代码已移除；看板 Copilot 抽屉与 MT5 归因能力已并入主应用） |
| [13 对话式因子研究](13-AlphaRsiX-对话式因子研究.md) | 网页对话研究卡、合成演示与正式 DEV 提交流程 | 🗄️ 历史归档（`/research` 与对话研究接口已移除） |

## 实施依据与变更纪律

1. 先核对 [生效规格 v2.2](../phase1-requirements-design.md) 和 [开发与验收规则](../../AGENTS.md)，再按上表进入相关专题。提案不能代替生效规格或真实验收；涉及核心算法、模型、红线或物理迁移时，先评审再更新对应定义。
2. 设计目标、已实现功能、离线验证、真实数据结论与生产部署分别记录。历史隔离验收记录保留在 [alpha-p0-acceptance.md](../alpha-p0-acceptance.md) 供查阅，不代表当前主分支代码结构。
3. 变更时只维护权威单一真源，其他材料链接引用；改入口或模块边界时，同步更新 [05 工程目录与重构边界](05-AlphaRsiX-工程目录与重构边界.md) 与本索引。
4. 当前工程保持六个 Maven 模块、19 条前端 SPA 路由（含 `/alpha-rsi`）及可选本机 `alpharsix-rsi-agent` 协处理器；严格遵守零未来函数、`HOLDOUT` 物理隔离与零自动实盘下单红线。
