# AlphaRsiX 对话式因子研究：演示与正式 DEV

> **历史归档（2026-12-19 已退场）**：本手册对应的前端页面（`/research` / `ResearchView.vue`）、对话研究接口（`DialogueResearchController`、`DialogueDevController`）及相关服务端实现已于 `b645107` 全部移除。本文仅保留作历史记录；当前离线策略归因与 AI 交互请使用 `/alpha-rsi` 工作台（见 [18–21 α-Rsi 文档](18-AlphaRsiX-AlphaRsi自进化总体架构与Phase1规格说明书.md)）。

原历史入口：**量化评估与数据 → Alpha 隔离研究 → 对话研究**（已移除）。用管理账号打开，输入「黄金过去 5 秒，未来 30 秒是否顺势？」生成可核对的研究卡；也可以直接编辑。确认研究卡和模拟成本后运行，在结果页看阈值 × 15 分钟价格区间分组，在版本页重新打开、比较规则指纹，或处理取消和重试。

## 网页、正式研究和 Tester 的区别

| 你想做什么 | 可用入口 | 结果如何使用 |
|---|---|---|
| 用一句话试一个假设 | 网页输入问题、确认研究卡、运行内置合成回放 | 观察事件、分组和模拟成本，结果始终为「证据不足」 |
| 验证真实 XAUUSD 因子 | [获准数据准备](../training-tick-admission.md)后可提交已预登记的正式 DEV；HOLDOUT 仍走独立离线流程 | 结论只覆盖冻结的券商、品种、数据和成本口径；不能从合成阈值迁移 |
| 核对 EA 是否复现因子 | 独立评审完成后，用同一份报价比对 Tester 事件；签署批准后可打包 | 只有 Tester 交付，不向网页提供生成按钮，不向终端下发策略 |

需要核对哪些阶段已经合入、哪些还缺现场证据，见 [验收进度](08-AlphaRsiX-P0差距与验收跟踪.md)。

## 已实现

- 研究卡默认由本地受限模板生成，不保留原始问题。不支持的品种、观察窗和明确超出模板的规则拒绝。规则与合成数据版本一起计算不可变 SHA-256 指纹；同一浏览器会话重复提交去重。
- 内置固定、双边的毫秒级合成报价。使用触发前历史区间、5/10 秒中间价位移与首次越线，逐候选阈值去重，共用双方向观察冷却；对同一毫秒保留输入顺序，空档过长后重新预热。10/30 秒结果标签只用于结算。
- 模拟入场考虑延迟与双边报价，往返佣金和滑点按每单位 USD 扣除。分组统计展示事件数、顺势数与模拟净均值，跨阈值样本不可相加作为独立样本。
- 拒绝非内置数据版本、任意路径或字段。沿用控制面管理员鉴权，不扩大查看角色权限。会话不能读取、取消其他会话任务；单执行器与有界队列；取消后不发布结果。演示运行记录在当前进程最多保留 64 条，终态 2 小时过期，后端重启不会保留；浏览器当前页签可恢复会话。

## 当前门槛与后续

所有网页演示一律「证据不足」。正式 DEV 单独启用，Web 只提交已预登记、与冻结研究卡匹配的实验及读取报告摘要，不挂载正式报价或盲测档案，不提供 MQL5 按钮，不改变 A/B 数据准入或实盘设置。

## 可选：本机 Ollama 生成研究卡

默认不开启。运行 AlphaRsiX 的机器须已有 Ollama 和已安装的本地模型。Ollama 应用设置 `OLLAMA_NO_CLOUD=1` 后重启；不要把 Ollama 端口公开或反代到云端。给 AlphaRsiX 服务设置 `ALPHARSIX_DIALOGUE_OLLAMA_MODEL=<本机模型标签>` 后重启；服务只访问自身网络命名空间的 `127.0.0.1:11434`。容器若无法到达自己的回环地址上的 Ollama，保持关闭或按部署要求配置同一网络命名空间；不建议扩大监听范围。

在研究页每次可选择「用本机模型辅助生成」。只有勾选时才发送本次问题，不附带数据文件或运行记录。问题中不要输入交易账户、密钥或原始行情；检出明显的敏感内容时退回本地模板。模型只可补充未明确的观察窗、结果窗及方向，不能改变价格阈值、品种、资金或数据准入。程序校验结构并限时，失败退回本地模板；无论来源，都须人工确认后才可运行合成回放；若用于正式 DEV，必须与已独立预登记的冻结卡匹配。不支持云模型或浏览器传入模型地址。此功能不下载模型、不调用外部接口、不触发实盘。

## 正式 DEV：网页提交，隔离执行

正式入口默认关闭。先用下方的预登记与 A/B 数据准入流程准备 XAUUSD 原始双边报价、独立签名清单、冻结研究卡、原 EA 机会以及成本证据。入场清单和成本复核不是网页生成的；几分钟样本、外部 M1 重建、未核验成本都不能替代这些材料。

1. **隔离研究库。** 迁移所有者在隔离库安装研究链的 V10，不在普通业务库运行这条迁移。Web 和执行器使用非所有者身份，只新增 `ah` schema 的 USAGE、`ah.dialogue_dev_request(text,text,jsonb)` 的 EXECUTE；不直接开放表、schema CREATE 或登记权限。Web 用现有管理鉴权并映射到已登记的工作区 `MANAGE`，执行器用独立的 `DIALOGUE_WORKER` 身份，凭据不共用、不写日志。现有队列 `DEV` 必须经管理员启用。
2. **签名材料与登记。** 专用执行环境只挂载不可变的 DEV 材料，每个包以 `review.json` 原始字节的 SHA-256 为目录名，公钥文件单独固定。CLI 的 `inspect <reviewManifestSha256>` 校验签名及登记身份，输出受限元数据；独立登记方核对凭证与材料后写入 `ah.dialogue_dev_input`，批准当前冻结版本。输入哈希、研究卡、区间或成本变化需新登记，不能在旧记录就地改写。Web 不接收目录、上传 Tick 或登记盲测。
3. **运行。** 完成隔离部署验证后，Web 才开启 `ALPHARSIX_DIALOGUE_DEV_ENABLED=true`（仍需要隔离研究库配置）。从「对话研究 → 正式 DEV」选择已批准的冻结卡，确认再提交。页面的「已批准，可排队」不是工作器在线证明；受限执行器领取后独立校验实际挂载与签名。一次运行绑定工作区、申请人和不可变输入；重复提交看原任务。工作器重启后结果仍保留；租约到期且被检测后标失败，任务不会静默重算，人工重试保留尝试记录（最多三次尝试）。任务取消或租约失效后的旧进程不能交付结果。
4. **验证和回滚。** 先用隔离数据库、独立测试密钥及合成签名夹具验证从登记、排队到 TRAIN/VALID 摘要，不把夹具当真实行情成果。对比同一批机会的原策略、普通动量、价位阈值过滤的成本后均值和保守下界；决定是否值得送独立评审。回滚时关闭正式入口并停专用工作器，保留研究库记录和普通演示，不删除迁移或用合成模式冒充正式运行。

Web 无 worker 入口，也不持有独立 HOLDOUT 挂载或审批材料；正式 DEV 报告不授予 EA 导出、策略批准或交易权限。

#### 专用执行器启动

用与 Web 同一版本的 Spring Boot 包运行 `PropertiesLauncher`。在专用执行环境配置 `ALPHARSIX_DIALOGUE_DEV_ROOT`（只读目录）、`ALPHARSIX_DIALOGUE_DEV_PUBLIC_KEY`（目录之外的 X.509 DER 公钥文件）和 `ALPHARSIX_DIALOGUE_DEV_KEY_SHA256`（从信任方独立获得的公钥摘要）。执行时还需 `ALPHARSIX_DIALOGUE_DEV_JDBC_URL`、`ALPHARSIX_DIALOGUE_DEV_DB_USER`、`ALPHARSIX_DIALOGUE_DEV_DB_PASSWORD`、`ALPHARSIX_DIALOGUE_DEV_WORKER_KEY`。凭据从专用密钥管理注入，不作为命令行参数；远程库按既有安全连接规范配置。不要为通过检测把数据改挂到 Web。

```bash
# 先将 SERVER_JAR 指向本版本的 server 可执行包；此命令不启动 Web。
java -Dloader.main=com.quant.alpharsix.server.service.DialogueDevWorkerCli \
  -cp "$SERVER_JAR" org.springframework.boot.loader.launch.PropertiesLauncher inspect "$REVIEW_MANIFEST_SHA256"

# 每次最多领取一条；由隔离主机有界调度，超时上限短于五分钟租约。
timeout 280s java -Dloader.main=com.quant.alpharsix.server.service.DialogueDevWorkerCli \
  -cp "$SERVER_JAR" org.springframework.boot.loader.launch.PropertiesLauncher run-once
```

登记用 `inspect` 的回执，不从网页表单拼接。数据库字段映射如下：

- `evidenceSha256` → `manifest_sha`，`planSha256` → `plan_sha`，`sourceSha256` → `source_sha`，`baselineSha256` → `baseline_sha`，`costSha256` → `cost_sha`；
- `evaluatorVersion` → `evaluator`，`card` → `card`，`train` 与 `validation` 的 UTC 毫秒边界写入对应的 `train_from/to` 和 `valid_from/to`；
- `workspace_id` 由登记者分配；只有独立复核成本后才设置 `costs_verified`。新登记默认 `approved=false`，核对工作区、品种和材料后才批准。

签名者、登记者和页面使用者按既有审批分工；`run-once` 不会启动自动交易、盲测或策略导出。

## P1：独立离线评审与 Tester 批准包

正式资料不接到网页或模型。签名者须先用现有 A/B 准入流程和 `train_registrar.py verify` 核验来源，核对原始双边报价、Bybit-Live-2 的 `XAUUSD.s` 映射和券商时钟，另行复核固定 EA 版本、完整入场机会清单及对应净结果、账户成本。只准备覆盖所需的报价切片，不必把多年 Tick 复制进研究任务。短样本、合成 Tick、账户成本不明的归档不签正式收据。

1. **预登记。** 把研究卡及计算计划写入 `plan.json`。顶层是 `card`、`plan`；后者包含 `train`、`validation`、`holdout`（UTC 日边界、半开区间：`fromUtcMs`、`toUtcMs`）、`candidates`（`band`、`thresholdUsd`）、`ordinaryThresholdUsd`、`signalMaxAgeMs`、`minDays`、`minOpportunities`、`minAccepted`、`costsVerified`。阈值须落到同一张冻结研究卡的网格。DEV 用 TRAIN 选择、用独立 VALID 判断是否值得送审，两者不读取 HOLDOUT。
2. **独立材料。** 常规评审机得到只读 DEV 材料；另一处独立机只在获批时得到 HOLDOUT 材料。每个目录固定有 `review.json` 和 64 字节 `review.sig`，Ed25519 签名覆盖域前缀 `ALPHARSIX_DIALOGUE_REVIEW_V1` 加一个 LF，再加清单的准确字节。清单写入同名 `schema`，`stage`、`venue`、`brokerSymbol`、`dataKind: ORIGINAL_BID_ASK`、`costsVerified`、`sourceProofSha256`、`costProfileSha256`、`baselineSha256`，以及 `files` 的文件 SHA-256 和 `quoteSlices` 的 `file/fromUtcMs/toUtcMs`。每个 `ticks-NNN.csv` 的列为 `utcMs,bid,ask`，毫秒非降序、含足量因果预热；不跨区、每片最多 10 万报价。 `expected.json` 是冻结 EA 的入场清单（`id,entryUtcMs,direction`）；`opportunities.json` 同序且增加 `closeUtcMs,netUsd`。所有输入哈希都在读入前校验，拒绝符号链接和未签名材料。
3. **只读运行。** 原使用 `PropertiesLauncher` 启动方式（原 `alpharsix-research/docs/independent-artifact-store.md`，已移除），主类换成 `com.quant.alpharsix.server.service.DialogueReviewCli`（已移除）。参数：`DEV 材料目录 独立公钥DER 公钥SHA256 新报告.json`。HOLDOUT 的参数在末尾额外加独立审计目录，并要求签入 `frozen.json`（`devResultSha256,planSha256,costProfileSha256,baselineSha256,candidate`）；只有评审者确认 DEV 有支持证据后才签。盲测以同一来源摘要为单位只消费一次。按下文恢复流程区分占用前失败、占用后中断和报告发布失败。材料与审计目录不要挂到 Web 进程。
4. **解释结果。** 同一批基准 EA 机会计算原策略、普通动量过滤、价位阈值过滤。过滤掉的机会计零，不以减少交易次数抬高结果；比较 UTC 日的增量，缺样本、成本证据或保守下界不支持都不升级。按 UTC 日计算的下界是诊断，不是跨试验校正后的统计置信区间，不能替代研究登记和人工审批。评审输出只供复核，不自动发布。
5. **MT5 交付。** [模板、仅 Tester 使用的校验壳及逐事件比对](../../scripts/mql5/dialogue-factor/)均不发单。独立评审者必须核对冻结配置、干净编译记录，以及对同一报价输入的实际 Tester 事件一致性。签署独立的 `ALPHARSIX_DIALOGUE_EXPORT_V1` 批准后，`alpharsix-research/alpharsix_research/evaluation/export_dialogue_mql5.py` 才能打包 Tester 源码和冻结配置；只产出新的 ZIP，不包含原始行情，不改终端。批准文件 `approval.json` 的签名域是 `ALPHARSIX_DIALOGUE_EXPORT_V1` 加一个 LF，再加原始 JSON 字节。清单必须签入 `testerRunVerified: true`、`compileVerified: true`，绑定 `holdout-report.json`、`parity-report.json`、`metaeditor.log` 及两份 MQL5 源码摘要。参数见脚本 `--help`。带合成夹具的通过只证明实现可运行，不是正式验收。

当前未使用独立签名的真实 Bybit TRAIN/HOLDOUT、账户成本证明或固定 EA 交易清单。没有这些材料，不应给出盈利阈值或发布正式包。


### 独立 HOLDOUT：占用、故障与恢复

- 仍使用 `HOLDOUT 材料目录 独立公钥DER 公钥SHA256 报告.json 审计目录`。用独立评审账号在受控 Linux 文件系统执行；审计目录固定、持久并限制访问，不与签名输入和发布目录重叠，不为同一来源另建审计目录。文件系统须支持安全目录遍历、硬链接及文件和目录同步写入。审计目录和报告保留独立离线备份。
- **未占用：** 验签并核对冻结 DEV 绑定、区间、输入文件类型及大小、输出和审计目录；这里不读报价或机会结果的内容。此时准备失败，可修复目录或换用尚未存在的报告路径后重试。
- **已占用：** 按来源唯一创建 `.used`，绑定签名清单、预登记计划和冻结 DEV 报告。完成计算时先在审计目录持久保存 `.completed`（含受绑定摘要保护的报告），再发布。保留原签名元数据和同一审计目录，恢复时使用相同命令及身份绑定，可指定新的报告路径；已存在且字节完全一致的报告不重写，其他已有文件不覆盖。恢复只发布已完成报告，不再次读取盲测载荷或计算。
- **已占用但无可验证的完成记录：** 停止并交独立评审人调查。不删除、移动或替换 `.used`，不新建审计目录绕过占用，也不为历史旧回执补造报告。即使失败源于占用后发现文件哈希错误，也不自动重跑。
