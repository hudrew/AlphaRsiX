# 独立制品验真：字节校验和数据库门禁

`IndependentResearchArtifactVerifier` 是服务端字节校验组件，不是新的发布授权。V7 实现了数据库门禁，应用层的内部协调器已串联 V7 和文件校验，但没有公开端点，也未在默认服务中启用。默认未启用，已有 V5 回执不受影响，也不会被重新标记为独立验真。

组件仅从独立、封存、服务端只读的挂载读取 `<workspace UUID>/<task UUID>/<lease epoch>/`。由受信任的登记方提供固定文件清单和摘要（含原始清单自身），不信任目录里的自报摘要。它校验实际字节、固定文件集合和读取上限，拒绝符号链接、其他任务目录的替代和不支持安全相对读取的文件系统，并返回本次实际验过的摘要原始字节。只读挂载不能阻止另一个主体在挂载外改写同一份数据；部署时还必须由独立写入者或存储版本机制封存，工作器不能改写封存版本。

V7 对显式启用的 DEV 实验提供两个数据库操作。默认保持 `independent_receipt=false`；只应在新注册的 TRAIN/SYNTHETIC 实验排队前开启，不要给现有任务切换此标志。

1. 可信服务以工作器凭据摘要、任务 ID 和租约代号，以及由独立封存方提供的版本 ID 和固定摘要清单调用 `ah.prepare_sealed_receipt`。先提交这个短事务，再读取文件；票据绑定工作区、任务、租约、计划、数据和品种登记，最长 45 秒且不超过签发时剩余租约。一个租约只能绑定一个封存版本；到期需要重新领取任务。
2. 服务端用字节校验组件读受信任版本，核对登记的计划与输入，不接受工作器指定的路径或摘要。只有全量检查通过才把实际验过的摘要原始字节交给 `ah.finalize_sealed_receipt`。它复查租约与登记，比较原始摘要 SHA-256，原子写入验真回执、产物及完成事件。旧的 `complete` 不能写入选用了 V7 的任务结果。常规流程在完成与发布前均由服务端核验受限挂载内的制品。V8 要求新发布绑定本次尝试的制品摘要。选择独立封存流程时，还必须有匹配当前审批和登记的已完成回执。此前发布的记录继续可读。

两个函数不向 PUBLIC 开放，也不要授予普通 HTTP 帐号；迁移所有者、受信封存方和验真服务凭据需要隔离。代码入口为 `SealedResearchCompletion.open`。每个验真进程只创建一个实例，用专用、非迁移所有者的数据源。两次 JDBC 调用各自提交；中间读文件不持有数据库事务。每进程限制同时验真的任务数，读取循环检查票据期限并有总字节上限。应用只能从可信登记方接收已封存版本的元数据；不接受工作器提交的目录、哈希或封存 ID。如果最终提交结果不明确，应先读取任务状态，不把网络失败当成任务回执失败。

已用临时原生 PostgreSQL 17.6 和专用验真数据库角色验证 Java → 租约票据 → 合成文件字节校验 → 单次数据库完成；本机测试用临时目录替代生产只读挂载。尚未配置生产验真角色或独立封存存储，也没有接入线上工作器路由。不能在真实环境启用开关，直到独立存储与调用链完成并通过原生 PostgreSQL 的权限、并发和恢复验证。BLIND、HOLDOUT、实盘不在范围内。

## 隔离 DEV 执行器交接（V9）

V9 在保留既有九文件回执的前提下，增加真实工作器十文件清单（额外包含 `manifest.json`）。新入口要求十文件，且清单中的 `manifest.json` 哈希必须与预登记输入一致（Java 与数据库双重检查）。普通 HTTP 完成和发布路径不变；数据库仍禁止普通执行器完成选择独立回执的实验。

1. 仅用临时隔离研究库与合成 DEV 实验验收。用迁移身份安装 V2–V9，在任务提交**前**为新实验启用 `independent_receipt=true`。工作器在独立进程中显式以 `ALPHA_WORKER_SEALED_HANDOFF=1` 启动。验本地输出后仅续约一次并输出 `pending_independent_receipt` 和 workspace、task、epoch 定位符；不提交工作器摘要，不输出凭据，不把“待封存”当作完成。
2. 独立登记方将对应 worker staging 的原样产出转存成不可变版本并重新计算全部十文件 SHA-256，包括 `manifest.json` 和 `checksums.json`。由登记方根据预登记计划/数据和真实租约独立核对后，生成 JSON（精确字段 `workspace`, `task`, `epoch`, `seal`, `plan`, `input`, `symbols`, `inventory`；其中 `seal` 是不可变版本 UUID）；用 Ed25519 对 ASCII 域 `ALPHARSIX-DEV-SEALED-RECEIPT-V1` 加一字节 NUL 再加 JSON 原始字节签名。签名文件为 64 字节原始签名，公钥为 X.509 SPKI DER；不可使用工作器提供的摘要、密钥或挂载路径。验真进程读取外部固定的公钥和只读挂载 `workspace/task/epoch`，不能替代独立封存。
3. 为私有验真进程配置 `ALPHARSIX_SEALED_RECEIPT_ENABLED=true`、`ALPHARSIX_SEALED_STORE`、`ALPHARSIX_SEALED_REGISTRAR_PUBLIC_KEY`、当前租约持有人的 `ALPHARSIX_SEALED_WORKER_FINGERPRINT`（凭据 SHA-256，由可信运行方注入）、`ALPHARSIX_SEALED_JDBC_URL`、`ALPHARSIX_SEALED_DB_USER` 和 `ALPHARSIX_SEALED_DB_PASSWORD`。凭据从私有秘密管理注入，不放命令行或日志；使用隔离数据库端点及明确的 JDBC 连接/读超时。验真角色只获 `ah` schema 的 USAGE 及 V7 两个验真函数的 EXECUTE，不获普通 `ah.request`、schema CREATE 或表写权限，不能属于迁移所有者角色。启动检查不替代实际数据库角色审计。
4. 使用原 Spring Boot 包的 `PropertiesLauncher` 运行私有 CLI；**不是**用 `java -jar` 启动 HTTP 服务：

   ```bash
   mvn -B -ntp -f alpharsix/pom.xml -pl server -am -DskipTests package
   java -Dloader.main=com.quant.alpharsix.server.service.SealedResearchReceiptCli \
     -cp alpharsix/server/target/alpharsix-server-1.0.0.jar \
     org.springframework.boot.loader.launch.PropertiesLauncher sealed.json sealed.sig
   ```

   成功只打印任务 UUID；不启用、签名错误、V9 以外的完整清单或过期租约均不回退到旧路径。工作器交接后不继续续约；封存、签发和验真要在当前租约内完成，验真票据最多 45 秒且不超出租约。若未赶上，先由管理身份读状态；仍无回执时由队列过期及重领流程创建新 epoch，不重用旧签名或封存 ID。网络结果不明时也先查状态，不把重试当作新任务。
5. 管理者仍从现有发布入口人工发布。必须给 HTTP 服务的受限制品根提供同一不可变版本的只读视图，按现有发布路径 `workspace/task-epoch` 绑定同一封存内容（不能用符号链接或开放 worker 的可写目录）。发布检查会再次核对原样 checksum 索引和登记；V8 拒绝没有当前有效独立回执的发布。未提供封存视图或失败时不要绕过门禁。

普通工作器模式保持默认；没有额外 HTTP 入口、自动盲测、生产存储配置或生产发布。独立封存方是独立运维职责，不由工作器模拟或自行签署。
