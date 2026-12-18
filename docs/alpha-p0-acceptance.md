# AlphaRsiX P0 隔离实施与验收记录

> 下文保留当时的验收命令与结果。当前入口见[研究命令迁移手册](../alpharsix-research/docs/local-command-migration.md)，不要直接运行历史旧路径。

2026-12-13，Codex 实施及自审。当前目录无 Git 元数据，未产生提交。依据 [实施与验收方案](v3.0/04-AlphaRsiX-项目实施与验收方案.md)。本次允许在隔离环境实现并验证 P0c、P0d。**结论为合成开发链路通过，P0 整体仍未达到发布条件。** 未接入实盘、未外发通知、未更换运行实例及数据库、未公开发布。

[运行指南](../alpharsix-research/README.md) · [合成报告](../alpharsix-research/evidence/demo/report.md) · [结果明细](../alpharsix-research/evidence/demo/summary.json) · [分折记录](../alpharsix-research/evidence/demo/folds.json) · [验收输出](../alpharsix-research/evidence/tests.txt)

## 已验证的范围

| 阶段 | 入口和证据 | 本轮结果 |
|---|---|---|
| P0a · B01～B03 | 六个 Maven 模块、旧 8 表、17 个页面、[旧 API 清单](../alpharsix/server/src/test/resources/legacy-api-routes.txt)、[OpenAPI 快照](../alpharsix/contracts/openapi.json)、独立 SDK 样例 | 首次隔离基线 98 项 JUnit 通过。兼容测试保留 150 个方法与路径组合，另精确检查 4 个研究接口。无 Spring、无外网、只用三个核心 JAR 的消费程序运行成功 |
| P0b · D01～D04 | [研究参数](../alpharsix/test-fixtures/config/alpha-001.yaml)、[原始清单](../alpharsix-research/evidence/manifest.json)、[产物校验值](../alpharsix-research/evidence/demo/checksums.json) | 含新旧日切、规格时段、因子前缀、双向 8.40 金额夹具。独立 JVM 重跑后 Java 输出一致，Python 以原始报价重算各行并核对，报告、Parquet 和校验值全部相同。改动标签一个字节即拒绝，未留下可发布摘要 |
| P0c · S01～S04 | [Flyway 增量](../alpharsix/server/src/main/resources/research)、[PostgreSQL 场景](../alpharsix-research/tests/integration/postgres/check_pg.py)、[执行器](../alpharsix-research/alpharsix_research/runtime/worker.py) | 空库 V1～V4 启动。100 次并发提交只建 1 个任务，同键异体拒绝。双执行器竞领、过期续租与回写、取消竞态、重复完成及发布、跨空间访问、撤权、两个空间重叠保留区申请均验证。本地投影重复消费无新增记录 |
| P0d · W01、O01～O03 | [研究中心](../alpharsix-web/src/views/ResearchView.vue)、[隔离联调](../alpharsix-research/tools/_internal/smoke.sh)、[恢复校验](../alpharsix-research/evidence/restore.sha256) | 显式审批的合成数据通过 Nginx、Spring、Python、PostgreSQL 走完提交、领取、复核、批准和读者查看。18 条 SPA 路由返回首页。Edge 无头浏览器以模拟响应检查研究页深浅主题、查看摘要、空态与失权清空。逻辑备份恢复后禁用队列、撤销凭据、废弃在途租约，再逐表比对四类记录摘要 |
| 兼容回归 · S05 | 原 AI、提醒、MT5、Quartz、SSE、CLI 及下载测试 | 隔离 Compose 强制编译运行 104 项 Java 测试、17 项 Vitest，另有 5 项 Pytest。最终同源复跑复用构建缓存。既有测试通过仅证明已覆盖场景，尚未完成旧业务域的数据迁移 |

### 兼容盘点

原控制面仍通过 AlpharsixPortalContext 和任务历史文件管理旧批次，Quartz 及内存日志保持原入口。原挂载为配置、SQL、Tick、预热与输出，Nginx 数据目录为 dashboard_data。研究执行器只挂载单个独立的开发分区，未把分区放入静态目录。盘点时有 30 个历史批次目录、任务历史 2 条，仅统计规模，未复制历史业务内容。CLI 保留原 BacktestRunner，研究独立使用 AlphaReplay。SDK、CLI 和服务 1.0.0，Web 1.8.0，研究工程 0.1.0，研究文件 schema 1，Bridge 1.20，Tester Agent 1.2.0。参见 [镜像摘要](../alpharsix-research/evidence/images.txt)、[Java 包摘要](../alpharsix-research/evidence/java-packages.tsv)、[Web 依赖](../alpharsix-research/evidence/web-licenses.tsv)、[Python 依赖](../alpharsix-research/evidence/python-packages.tsv)。

旧演示固定为 72 小时、Mock、单线程、UTC。各品种特征文件均有 6,134 条记录。XAUUSD、EURUSD、USDJPY、GBPJPY 时间线依次为 627、658、634、638 条。对比重构前后的 [8 份 CSV 摘要](../alpharsix-research/evidence/baseline.sha256)，逐字节一致。

### ALPHA-001 开发判断

样本为 2026-01-05 至 2026-01-08 UTC 左闭右开的合成行情，按交易日切换指标，按 UTC 日块统计。MTF-01 主视界 3 根 M5，REV-01 为连续对照。延迟 250 毫秒，报价最大等待 5 秒。常态、压力和零额外滑点均沿用 InstrumentSpec。种子 1729，预设抽样 2,000 次，开发演示下限为每组 30 条、20 个有效块。达到样本要求前不计算显著性。开发区默认值未作为真实盲测预登记。

共 284 个首次切态事件，固定视界与屏障合计 568 条标签，三档成本共 1,704 行。每品种 A=71、C=2，仅 3 个日期块。B−C 点估计不支持独立结论。没有消费真实保留区。受管工作流里的“发布”只指测试空间内的聚合数据可见性。

### 失败与修复记录

1. 旧路由断言首次发现 4 个新映射。保留原集合，另列 4 条新映射做精确集合检查。新功能默认关闭和未认证拒绝均已补测。
2. 首次受管演练中，计算子进程清理环境后无法从 PYTHONPATH 找到 PyArrow。任务进入 FAILED。改用容器标准 site-packages 只读挂载，换新空库完整复验。
3. 增加 folds.json 时两次回放使用了不同版本的 Python 脚本，校验发现新增文件和校验值差异。verify.sh 现先复制受测脚本和锁文件再执行，两套完整输出复核一致。

## 尚未达到的退出条件

| 严重程度 | 证据与影响 | 剩余工作 |
|---|---|---|
| 阻断真实研究 · D02、D03、S04 | data/ticks 现有 EURUSD、USDJPY 各 10 行，XAUUSD、GBPJPY 各 7,210 行，无匹配的原始来源、许可或独立分区证明。ResearchPartition 只能校验声明和摘要。当前真实数据不满足统一训练、验证及末两个月保留要求 | 由授权来源提供连续双边报价、日历和可审计来源链，在独立存储中封存后再核对缺口、节假日、提前收市、融资及费用。补齐静态时段与简单动量对照、功效估计和真实验证员流程。未满足前保留区执行器持续禁用 |
| 阻断上线 · S01～S05 | 研究库为独立增量，当前由测试脚本登记样例，任务回传聚合摘要。旧任务、通知、AI 缓存、配置与 MT5 归档仍走原入口 | 补齐受管数据、因子及制品全生命周期、服务端逐个文件核验、独立受限运行账户、Java 受管回放和显式复跑、原域脱敏 V1 回填与影子对账。不得重放旧控制许可或外部动作 |
| 阻断生产及开源发布 · W01、O01～O03 | 已做隔离逻辑恢复与路由检查，未验证完整 WAL 恢复、容量、全部旧页的交互和实际设备保护。当前无 Git 历史可供扫描，项目许可证未选定 | 补齐混合负载和故障演练、RPO/RTO、全页面回归、隔离终端核验、镜像层和第三方再分发审查。仓库拆分、许可证确定及公开发布仍需独立决定 |


---

## 2026-12-14 增量验收：构建修复 + P0-1 研究链路泛化与 XAUUSD 单品种试点

2026-12-14，Antigravity 实施及自审。依据 [04 实施与验收方案](v3.0/04-AlphaRsiX-项目实施与验收方案.md)（§1.3）与 [10 XAUUSD 单品种先行与多市场扩展实施方案](v3.0/10-AlphaRsiX-XAUUSD单品种先行与多市场扩展实施方案.md)。本次完成紧急构建修复、工作区清理、P0-1 研究链路去硬编码泛化（`1..N` 品种 + 按需 `fxPairs` + `FeeModel` + 声明式 `MarketRuleRegistry`）以及 L1/L2 快速验证入口。**结论：构建修复与 P0-1 合成隔离验收全部通过，旧 4 品种基线 100% 兼容；真实历史数据准入（P0-2）与正式盲测仍未执行，不构成实盘或 OOS 盈利结论。**

### 执行环境与制品摘要

* **环境**：WSL2 Ubuntu 24.04 + Docker Engine 29.10.0 + `maven:3.9-eclipse-temurin-25` + `node:24-alpine` + `postgres:16-alpine` + Python 3.12.3 + `uv 0.8.22`（全程 `TZ=UTC`）。
* **隔离验证镜像摘要**：
  * `alpharsix-lab:verify-2e00c4232763`：`sha256:6b4f3b0f3e7cd51241a3df5d114e9742153fe316d1e9632c642eccf36f26936e`
  * `alpharsix-web:verify-2e00c4232763`：`sha256:3f435236f7c9195a12eab208f4a6b3b7d8ffa19fd1440eb41c6c8989f1be6b61`
* **核心隔离检查**：`alpharsix/engine` 与 `alpharsix/indicator` 零改动、零黄金特化分支、仅依赖 `alpharsix-common`。

### 验收明细（覆盖 B01/B03/D01/D03/D04 · AT01/AT03/AT06/AT08/AT10）

| 验证项 | 执行命令 | 实测结果与证据 |
|---|---|---|
| 核心 SDK 隔离编译 | `bash alpharsix-research/check_sdk.sh` | **PASS**：`common`/`engine`/`indicator` 与 `AlphaSampler` 独立编译通过，8 周期 `M5 close=1.10005` |
| L1 秒级研究环 | `UV_OFFLINE=1 bash alpharsix-research/verify_l1.sh` | **PASS**：`check_contracts.py`（6 模块、核心隔离、17+1 页面、150 旧路由）+ `17 passed in 0.47s`（覆盖单品种 XAUUSD 无 USDJPY、非 6 字母 `BTCUSDT`/`AU2606` + `BPS_OF_NOTIONAL`、`MISSING_FX` 拒绝、正反向 FX 折算） |
| L2 增量 Java 环 | `ALPHA_OFFLINE=1 bash alpharsix-research/verify_l2.sh` | **PASS**：`check_sdk.sh` + 9 个核心/研究测试类全绿（含新增 `AlphaReplayGeneralizationTest` 6 项，验证 4 品种 `alpha-001.yaml` 的 `labels.json` 与 `ledger.json` SHA-256 与历史基线逐字节一致） |
| XAUUSD 单品种试点双次复现 | `AlphaReplay --plan xauusd-pilot.yaml` → `research.py`（`P1`/`P2`） | **PASS**：无 `USDJPY.bin` 依赖；`manifest.json` 与 `summary.json` 均输出 `universe_scope=SINGLE_INSTRUMENT_PILOT`；`71` 样本（`A=71, B=48, C=2, D=21, B−C=87.7080`）、`426` 行台账；`P1`/`P2` 与 `reportP1`/`reportP2` `diff -qr` 零差异；Parquet、Report、Checksums 完整产出 |
| 完整隔离回归套件 | `UV_OFFLINE=1 ALPHA_OFFLINE=1 bash alpharsix-research/verify.sh` | **PASS**：`110` 项 JUnit（原 104 + 新增 6）、`17` 项 Vitest、`17` 项 pytest 全绿；4 品种 A/B 逐字节一致；篡改 `labels.json` 拒绝；18 SPA 路由 + 受管任务闭环通过；PG 100 并发/租约/盲测隔离/备份恢复四表哈希完全一致；根 `docker-compose.yml` 校验通过 |

### 本轮发现并同步修复的问题

1. **`alpharsix/Dockerfile` 与 `verify.sh` 构建失效**：根目录已无 `pom.xml`，移除无效 `COPY pom.xml ./` 与 `cp pom.xml`，在 builder 阶段切换 `WORKDIR /build/alpharsix` 并更新 `.dockerignore`（纳入 `xauusd-pilot.yaml`、排除 `.openviking/`），删除根目录残留 `HTTP` 文件。
2. **`alpharsix/server/pom.xml` Spring Boot 4.2 Starter 漂移**：工作区残留 `spring-boot-starter-aop` / `spring-boot-starter-web` 导致 Spring Boot 4.2.0 BOM 解析失败，已对齐恢复为 `spring-boot-starter-webmvc`、`spring-boot-starter-restclient`、`spring-boot-starter-aspectj`、`spring-boot-configuration-processor` 及 `spring-boot-starter-webmvc-test`。
3. **`alpharsix-research/statistics_alpha.py` 边界缺陷**：修复 `continuous()` 在常量序列早返回缺失 `duplicate_cuts` 字段以及 `walk_forward()` 未判空 `r.get('group')` 引发的 `KeyError`。
4. **`alpharsix-research/tests/integration/http/smoke_http.py` 协议解包**：兼容 `/api/system/schema` 经 `ApiResponseBodyAdvice` 包装的 `data` 字段（与 `ControlPlaneIntegrationTest` 口径一致）。

### 剩余限制与回退说明

* **剩余限制**：本次 `xauusd-pilot.yaml` 验证仍基于确定性合成行情，未导入真实合规 `XAUUSD` 双边报价，未触碰或开启保留区；`D03/D04` 真实交易日历、跨日融资/税费与正式双基线/功效门槛将在 P0-2 实施。
* **回退方式**：保留默认计划 `alpha-001.yaml` 与原有 150 旧接口、8 张表及 `verify.sh` 入口不变；若需回退单品种试点，仅停用 `--plan xauusd-pilot.yaml` 即可回到旧 4 品种路径，零影响线上服务与 MT5 控制授权。

---

## 2026-12-14 增量验收（二）：P0-2 结算日历、跨日费用、双基线、四结论判定与功效脚本

2026-12-14，Antigravity 实施及自审。依据 [06 盈利因子研究方案](v3.0/06-AlphaRsiX-盈利因子研究方案.md)（§3～§6）与 [08 P0 差距与验收跟踪](v3.0/08-AlphaRsiX-P0差距与验收跟踪.md)（§2）。本次完成 P0-2 全部代码侧结算与研究统计口径补齐，且保持 `alpharsix-engine`/`alpharsix-indicator` 零改动及旧 4 品种 `alpha-001.yaml` `labels.json`/`ledger.json` 逐字节兼容。**结论：P0-2 代码侧口径与反例夹具全套隔离验收通过；真实历史双边报价准入与保留区盲测仍未执行。**

### 执行环境与制品摘要

* **隔离验证镜像摘要**：
  * `alpharsix-lab:verify-6d3ccd07bafb`：`sha256:f9f793a02ce47da15850e3cac2655b9e95f90203b0c5e427ef77bdcae1eb3d1d`
  * `alpharsix-web:verify-6d3ccd07bafb`：`sha256:1f477b1a671b4802fc74819c611dc84255486ff3c3828384c3d0fbb2865883e5`
* **核心隔离检查**：`alpharsix/common`、`alpharsix/engine`、`alpharsix/indicator` 零修改、零黄金特化分支。

### 验收明细（覆盖 D01/D03/D04 · AT04/AT06/AT08/AT10）

| 验证项 | 执行命令 | 实测结果与证据 |
|---|---|---|
| L1 秒级研究环 | `UV_OFFLINE=1 bash alpharsix-research/verify_l1.sh` | **PASS**：静态契约通过 + `24 passed in 1.02s`（新增夏冬令时/周三三倍隔夜费计数、税费与正负跨日融资、`MARKET_CLOSED`/`MISSING_FINANCING` 对账、方向无关 `REV-01` `MID_PRICE_UNIFIED` + `trading_days` 零事件日、动量/静态时段双基线、四类正式结论夹具与 `power_alpha.py` 功效模拟） |
| L2 增量 Java 环 | `ALPHA_OFFLINE=1 bash alpharsix-research/verify_l2.sh` | **PASS**：`check_sdk.sh` + 9 个核心/研究测试类全绿（`AlphaSettlementTest` 扩展至 6 项，覆盖 DST+周三三倍隔夜费、税费与带符号融资、`MARKET_CLOSED`、`MISSING_FINANCING`；`AlphaReplayGeneralizationTest` 6/6 全绿，4 品种 `labels.json`/`ledger.json` SHA-256 逐字节一致） |
| 完整隔离回归套件（L3） | `UV_OFFLINE=1 ALPHA_OFFLINE=1 bash alpharsix-research/verify.sh` | **PASS**：`114` 项 JUnit（原 110 + 新增 4）、`17` 项 Vitest、`24` 项 pytest 全绿；4 品种 `summary.json` 大小 `36,697 B`（远低于 PG 64 KB 上限），通过 `smoke.sh` + `check_pg.py`（100 并发/租约/盲测隔离/备份恢复四表哈希一致）；A/B 逐字节一致；篡改拒绝 |
| XAUUSD 试点 + 功效 CLI | `AlphaReplay --plan xauusd-pilot.yaml` → `research.py` → `power_alpha.py` | **PASS**：`XAUUSD` `summary.json` `9,467 B`，`report.md` 输出动量基线覆盖 `100.0%`、静态时段覆盖 `42.3%`、统一中间价 `MID_PRICE_UNIFIED`；`power_alpha.py` 输出同步分块功效报告与 `recommended_min_group` / `recommended_min_blocks` |

### 剩余限制与回退说明

* **剩余限制**：`data/ticks` 仍为演示样本，尚未导入合规 `XAUUSD` 及 4 品种真实双边报价，未配置真实券商隔夜费率与节假日清单，未解封保留区。
* **回退方式**：所有新 Plan 字段（`marketClosures`、`taxBps`、`financing*`、`requireExplicitFinancingOnRollover`、`staticSessionUtcHours`、`minEconomicDeltaBp`、`alphaLevel`）均为向后兼容可选字段；未配置时自动沿用 `linear-v1`/`linear-bps-v1` 与旧 4 品种基线，零影响线上服务与 MT5 控制面。

---

## 2026-12-15 增量验收（三）：P0-3 基础特征宽表、预物化真实 Tick 标签与 L1 秒级因子脚手架

2026-12-15，Antigravity 实施及自审。依据 [09 受控自进化方案](v3.0/09-AlphaRsiX-受控自进化研究与自适应策略方案.md)（§3.1～§3.2、§4、§6.1 Stage 1）与 [10 XAUUSD 先行方案](v3.0/10-AlphaRsiX-XAUUSD单品种先行与多市场扩展实施方案.md)（§3 P0-3、§4 第 3 项）。本次完成 P0-3 极速研究底座代码实施与隔离验收，**`alpharsix-common`/`engine`/`indicator` 零修改，旧 4 品种 `alpha-001.yaml` 与 `verify.sh` 100% 兼容**。**结论：P0-3 极速探索底座（宽表导出 + 预物化真实 Tick 标签 + 未来扰动自检 + `trials_log.jsonl`）合成隔离验收全部通过；真实历史双边报价导入与保留区盲测仍未执行。**

### 执行环境与制品摘要

* **隔离验证镜像摘要**：
  * `alpharsix-lab:verify-e45291cf5096`：`sha256:ab1a3ad631a30fce3efc32828db1605376c8baa0fede490a0b8cf2a3ddc3cabf`
  * `alpharsix-web:verify-e45291cf5096`：`sha256:4efbb236ccb290cfe8ca414f5bd6d4ed880060749071bd14042fd8b88431a238`
* **核心隔离检查**：`check_sdk.sh` 与 `check_contracts.py` 已扩展至同时约束 `AlphaSampler` 与 `BaseFeatureSampler` 仅依赖 `common + engine + indicator`，编译期物理隔离一切标签、结算、AI 与 Spring 依赖。

### 验收明细（覆盖 D03/D04/E06 Stage 1 · AT01/AT06/AT08/AT10/AT19 前置）

| 验证项 | 执行命令 | 实测结果与证据 |
|---|---|---|
| L1 秒级研究环 | `UV_OFFLINE=1 bash alpharsix-research/verify_l1.sh` | **PASS**：静态契约（含 `BaseFeatureSampler` 隔离）通过 + `28 passed in 0.88s`（新增 `HOLDOUT` 防火墙拒绝、3 类未来泄露反例 100% 拦截、AST 静态沙箱拦截、`EVENT`/`CONTINUOUS` 插件评估与只追加 `trials_log.jsonl`） |
| L2 增量 Java 环 | `ALPHA_OFFLINE=1 bash alpharsix-research/verify_l2.sh` | **PASS**：`check_sdk.sh` 双采样器纯核心编译通过 + `BaseTableExporterTest` 2/2 通过（`BaseFeatureSampler` 前缀不变性 + `XAUUSD` 宽表双次逐字节复现及与 `AlphaReplay` 逐笔零差异对账） |
| 完整隔离回归套件（L3） | `UV_OFFLINE=1 ALPHA_OFFLINE=1 bash alpharsix-research/verify.sh` | **PASS**：`116` 项 JUnit（原 114 + 新增 2）、`17` 项 Vitest、`28` 项 pytest 全绿；A/B 逐字节一致；篡改拒绝；18 SPA 路由 + PG 100 并发/租约/盲测隔离/恢复哈希全绿 |
| XAUUSD 宽表端到端复核 | `BaseTableExporter --plan xauusd-pilot.yaml` → `factor_harness.py materialize/eval` | **PASS**：导出 `863` 条 M5 宽表特征行、`6,904` 条预物化标签行（`M5x3`/`M5x6`/`M5x12`/`M5x3_BARRIER` × 双向）；`mtf_01` 与 `AlphaReplay+research.py` 逐笔零差异（`A=71, B=48, C=2, D=21`, `delta_bc=87.708013` 精确吻合）；`mtf_01` 耗时 `178.41 ms`、`rev_01` `178.20 ms`、`ema_trend_gate` `160.83 ms`（远低于 `< 5s` 目标），`trials_log.jsonl` 完整记账 3 条 |

### 剩余限制与回退说明

* **剩余限制**：宽表导出与 L1 脚手架目前基于确定性合成行情验收，待导入合规 `XAUUSD` 原始双边报价后执行真实训练区宽表导出与六环节实测；`BaseTableExporter` 表达力边界仍限定为 `M5～D1` 级因子（高频 `MICRO` 订单流仍须回归 Java Tick 流）。
* **回退方式**：`BaseFeatureSampler`、`BaseTableExporter` 与 `factor_harness.py` 均为独立增量入口，不修改既有 `AlphaReplay`、`research.py`、150 旧 REST 路由与 8 张旧表；停用该入口即可无痕回退。

---

## 2026-12-15 增量验收（四）· AGENTS.md 工程优化复验

Codex 在 WSL2 Ubuntu 24.04、Docker Engine 29.10.0、Python 3.12.3 和 uv 0.8.22 下复验代码提交 `6e2b3cd280d60db6e79a1bfb762ddca195e52384`。输入采用仓库固定合成夹具和隔离 PostgreSQL 16 空库。验证范围对应 [08 P0 差距与验收跟踪](v3.0/08-AlphaRsiX-P0差距与验收跟踪.md) 中的核心隔离、旧接口兼容、合成研究流程和恢复检查。

| 验证项 | 命令或环境 | 实测结果 |
|---|---|---|
| L1 | `UV_OFFLINE=1 bash alpharsix-research/verify_l1.sh` | 静态契约通过，pytest 28 项通过 |
| 独立 SDK | `bash alpharsix-research/check_sdk.sh` | 双采样器独立编译及八周期 SDK 烟测通过，M5 收盘价为 `1.10005` |
| L3 | `UV_OFFLINE=1 ALPHA_OFFLINE=1 bash alpharsix-research/verify.sh` | 退出码 0。A/B 合成回放、报告和 Parquet 逐字节一致，篡改标签被拒绝。18 条 SPA 路由、权限拒绝、受管任务、100 次并发提交、租约、隔离保留区拒绝及备份恢复四类摘要检查通过 |
| Java 新执行 | WSL2 Temurin 25 禁网容器内 `mvn -o -B -ntp clean test` | 六模块 120 项 JUnit 通过，包含前缀不变性、预热因果、日历方向和任务历史回归 |
| 前端新执行 | Node 24 禁网构建阶段运行 `npm run test && npm run build` | Vitest 5 个文件、17 项测试通过，Vite 生产构建通过 |
| MT5 Agent | `python3 -B -m unittest discover -s scripts/mt5-tester-agent -v` | 3 项模拟测试通过，覆盖断网保留原件、补传、归档确认清理及服务端失败保留 |

L3 镜像构建的 `mvn clean verify` 和前端构建步骤复用同源缓存，合成回放、HTTP 联调和 PostgreSQL 恢复本轮实际执行。`verify-5c7fa56a382b` 的 Lab 镜像 ID 为 `sha256:d45cc86f7df0d1886a9c5d3f749ce56509bbf7841b60077b6ca858b3a6737468`，Web 镜像 ID 为 `sha256:e6ee8e0b95d420d6948ebdf3fadb05061066a8d192b236b9539dd28eb8b8c05a`。

独立 Maven 冷打包受离线依赖缓存限制。BuildKit 缓存缺少 Spring Boot 4.2.0 和 Spring AI 2.1.0 等 BOM，宿主机 Maven 3.10.1 缓存缺少 `maven-archiver:3.6.6` 与 `plexus-archiver:4.12.0`。独立回归使用宿主机已缓存的测试依赖和原始 POM，在禁网容器重新编译并跑完六模块测试。

验收前工作区干净，复验提交仅追加本节。`legacy-api-routes.txt`、`router/index.ts` 与 `check_contracts.py` 的 Git 对象摘要均与受验基线一致。真实历史报价、正式保留区盲测和真实 MT5 终端仍待独立验收。

---

## 2026-12-15 增量验收（五）· 受管研究制品核验与开发队列隔离

本次复核 [08 §2 授权和制品与真实盲测差距](v3.0/08-AlphaRsiX-P0差距与验收跟踪.md)。输入使用仓库固定合成夹具与隔离 PostgreSQL 16 空库。V5 扩展既有任务入口和审计记录，V2～V4 迁移原件保留。

| 范围 | 执行与证据 |
|---|---|
| L1 与旧契约 | `UV_OFFLINE=1 bash alpharsix-research/verify_l1.sh` 通过，32 项 pytest。静态门禁继续校验 150 条旧接口、17+1 页面及依赖边界 |
| 制品与摘要 | Linux 制品测试核对任务目录、注册输入、计划和逐文件摘要，拒绝被替换的文件、伪造汇总、越界清单及符号链接。验证完成后 V5 写入 `bundle_sha256`，发布前复验封存摘要 |
| 短事务和盲测隔离 | PostgreSQL 反例验证跳过制品证明、旧 lease epoch、超时、撤权、撤销实验审批及取消任务均被拒绝。开发执行器拒绝 `BLIND` 和 `HOLDOUT`，数据库在登记保留区消耗前验证队列和凭据能力 |
| L3 | `UV_OFFLINE=1 ALPHA_OFFLINE=1 bash alpharsix-research/verify.sh` 通过。Linux 六模块 124 项 JUnit 通过。隔离 HTTP 演练拒绝伪造汇总与已完成制品替换，原制品通过复验后可发布。合成回放、并发和恢复通过 |

初次离线构建在 Maven BOM 解析阶段退出。以现有工具链补齐本机构建缓存后，用原离线命令复验。制品一致性证据依赖受信执行环境与受限挂载。真实保留区和独立验证员流程仍待隔离验收。

## 2026-12-16 主分支交付与黄金五分钟样本验证

本节追加记录本轮证据，不替代前序历史验收。未部署；未修改 MT5 的 EA、交易权限、持仓或订单；未执行真实训练、盲测或交易。

| 工作项 | 基线与验证方式 | 可确认的结果 |
|---|---|---|
| GitHub 交付 | PR #1；Codex 在 `08b761f` 定向验证，远端合并 `7f74fbd`，两者 Git tree 一致 | Java 36 项、前端 10 项、Python 57 项通过；SDK、隔离 PostgreSQL 租约/回执、已有数据 V5→V8 升级验证通过。没有跑完整 Docker L3；GitHub Actions 因账单或支出限额未启动，不能记为 CI 通过。 |
| 原生 Tick 取样 | 从 MT5 历史报价窗口导出黄金 5 分钟，读取原始日期、毫秒和报价标记 | 3,167 条，无倒序；最大相邻间隔 584 ms。一次尝试更长区间在导出时卡住，未生成文件；缩为 5 分钟后成功。 |
| 本机隔离诊断 | `0a7afa8`；`python -m unittest -v test_native_mt5_flags` 及 `ingest_ticks.py audit --verify-mt5-flags` | 7 项定向测试通过，样本 767 条原生单侧更新验证通过，0 条拒绝。缺标记、标记不一致、无双边起点或越过异常间隔的反例被拒绝。该提交不是 GitHub 主分支的一部分。 |
| 无损归档 | 原始 CSV 压缩后流式解压，比较 SHA-256 | 137,197 B → 22,510 B，减少 83.6%；解压校验与原件一致。文件和登记草稿留在本机。 |
| 时间切片 | 本机原型用锁定的 PyArrow 20.0.0 生成 Parquet；按 UTC 的左闭右开 1 分钟时间窗读取并对照 CSV | Parquet 48,910 B；返回 623 条，顺序、时间戳及报价逐条一致；7 个数据块中只有 2 个与查询窗口重叠。未接入正式回测引擎，样本压缩率不是多品种容量结论。 |

**剩余范围：** 样本时间按已核对的单日偏移转换，不代表跨季时钟和交易日历已验证。长期保存和私有云用途的券商确认由用户转述，登记仍缺可复查凭证；不推定自动批量下载或对外分发已获授权。未上传数据，未独立签名；不把 5 分钟小样本用于盈利评估或实盘放行。

## 2026-12-16 时间窗隔离回放接入

本地隔离实现 `replay_tick_window.py`，旧 CSV 入口不变。6 项定向用例覆盖窗口上限、左闭右开、同毫秒顺序、哈希错配、非诊断来源和失序拒绝。使用 Java 25 离线构建 JAR，在禁网容器以小样本对照：一分钟窗口输出 623 个 Tick，和原 MT5 CSV 的时间、报价、顺序逐条相同；仅解码 2/7 个 Parquet 数据块，Java 报告同样记录 623 行且标为「实盘验收：未验证」。未部署、未上传原始报价、未运行 TRAIN 或实盘。

## 2026-12-16 独立研究制品验真接线

本地候选分支 `b4b6997` 增加默认关闭的独立签名验证入口。DEV 工作器可交接产物给独立登记方，不通过公开接口自行确认完成；验证程序使用专用 PostgreSQL 身份，核对独立签名、只读制品和已登记的输入清单。V9 保留旧合法票据兼容，并将新清单内的 `manifest.json` 与登记输入绑定。未改线上启用状态。

- 边界验证：Linux Java 25 定向 13 项通过；本地两项改动合并后的 Python 定向 32 项通过。
- 隔离 PostgreSQL 16 应用 V2–V9，通过领取、续租、回执、发布与越权拒绝验证。错误的 manifest 摘要被拒绝，未留下登记票据；匹配清单只产生一次成功发布。
- 真实独立封存服务、线上工作器部署、生产角色、真实训练和回放仍未开启。运行配置与失败恢复边界见 [独立制品验真](../alpharsix-research/docs/independent-artifact-store.md)。

**补测：独立验证程序 → 隔离 PostgreSQL 端到端通过。** Linux 下以已构建的 server 普通 JAR 和锁定依赖直接启动验证主类，使用临时 PostgreSQL 16（V2–V9）、专用低权限验真角色、独立 Ed25519 签名的合成清单和只读封存挂载。程序返回预期任务 ID；数据库核对为 SUCCEEDED、仅一份制品及一次已消费回执。离线缓存缺少 Spring Boot loader 打包依赖，单文件可执行启动包和 PropertiesLauncher 未验证；没有连接生产环境。


### 正式 TRAIN 输入门禁补充

候选实现要求明示合约类型，CFD 另登记券商原始品种；H1/H4/D1 预热文件需由签名登记绑定，未登记不会读取。见[真实训练 Tick 准入](training-tick-admission.md)。这不代表真实券商数据已签名，也不代表交易时段、佣金、隔夜费和滑点已经核验。


### 短线单策略开发样本外接线

完成 Java 微结构导出与 TRAIN 签名门禁共用、滑点证据状态、单策略冻结与开发样本外对照接线。结构对照不是实盘 EA；没有经独立核验的券商成本与正式盲测，不以开发结果关闭上线门禁。

## 2026-12-16 双路线 TRAIN 工具链验收

追溯：R03–R05 / R08 / R10–R11 → D01–D04 / S01–S04 → AT03–AT11。基线为 `13695bd`。执行：Dot；独立人工复核尚未发生。所有验证使用合成数据、离线模拟源或临时密钥，不涉及券商账户、已挂载真实行情、生产服务、真实 TRAIN 签名或正式盲测。

| 用例 | 执行入口 | 结果 |
|---|---|---|
| AT03–AT06：路线切换、分区、配置与签名 | `UV_OFFLINE=1 bash alpharsix-research/verify_l1.sh` | 退出 0；159 项通过、1 项需 Java 微结构出口的依赖用例在 L1 跳过。两条路线的合成输入均通过原件摘要、分区、独立签名和试点预检；错误时钟、占位许可和权限失败均拒绝。 |
| AT06 / SDK 与跨语言签名 | `ALPHA_OFFLINE=1 bash alpharsix-research/verify_l2.sh` | 退出 0；60 项 Java 检查及采样器隔离 SDK 编译通过，包含 OpenSSL 签名到 Java 逐字节验签。 |
| AT03：Windows 只读导出 | `python3.12 -m unittest discover -s scripts/mt5-tick-exporter -p 'test_*.py'`；MetaEditor 临时副本编译 | 退出 0；3 项合成 SDK/入库测试通过，MQL5 编译 0 错误、0 警告，PowerShell 语法无错误。未启动实盘终端。 |
| AT08–AT10：试点及微结构 | `UV_OFFLINE=1 bash alpharsix-research/run_xauusd_pilot.sh --synthetic --with-micro --out-dir <空目录> --lab-image <本轮离线编译镜像>` | 退出 0；Java/Python 对账 0 差异，11,683 行微结构特征及 280,392 行标签，校准报告标记 TRAIN_DEVELOPMENT_ONLY，结果仍为证据不足。 |
| DEV 打包 | `package_dev_bundle.py <合成试点 replay> --dev-root <隔离根> --expected-manifest-sha256 <原清单摘要>` | 退出 0；精确摘要目录、4 个回放制品经独立复算，`ARTIFACTS_READY`，且 `registered=false`。 |

静态复核：依赖锁文件、Java 生产准入、控制面生产端点和 V1 表未改；不包含真实行情、账户、私钥或临时制品。停用新增可选入口即可回退。真实采集、许可留证、合约时钟和成本核验、独立盲测均未验收。

**Docker L3（复验退出 0）**：`UV_OFFLINE=1 ALPHA_OFFLINE=1 bash alpharsix-research/verify.sh`。Java 174 项通过、2 项跳过；两次合成回放和 Parquet 逐字节一致，独立补跑 Java 微结构导出到 Python 读取用例通过。18 条 SPA 路径、DEV 提交和复跑、篡改拦截、隔离 PostgreSQL 并发租约和恢复哈希均通过。首次红灯是已有 DEV 四条路由没有写入测试的预期集合；本轮只补齐测试预期，150 条旧路由清单和实际生产路由均未改。L3 使用合成夹具，不关闭真实盲测退出条件。
