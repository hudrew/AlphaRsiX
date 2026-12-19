# 黄金跨资产参考与影子研究

黄金 K 线旁显示美元、美国 10 年期利率、白银、WTI 和纳斯达克参考。它不是新的 K 线数据源，也不会修改八周期行情计算、HALT、AI 实盘判断或 MT5 控制。代码提供独立只读适配与离线诊断，默认不假定实时授权，不发布模型概率。

## 在图表上怎么看

打开工作台的 K 线页（/chart），选择 XAUUSD 或已有受支持的黄金后缀映射。「黄金关联行情」可收起，全屏图表不展示该栏。切换「较前收盘 / 结算」「近 5 分钟」「近 15 分钟」「近 1 小时」，点击品种看实际来源、合约、参考口径和时间。页面可见时约每 3 秒请求本系统最新快照，不会直接访问供应商，也不是行情更新频率保证。

| 显示分组 | 要核对的口径 |
|---|---|
| 美元（DXY） | 现金美元指数、DX 期货与其他美元代理不是同一个标的。 |
| 美国 10 年期（US10Y） | 名义收益率的水平用百分数，变化用基点。ZN 期货则是合约报价点数和价格变化百分比，不能换算成 10 年收益率。 |
| 白银（XAGUSD） | 区分现货、XAGUSD CFD 和 SI 期货；券商代码不证明底层是现货。 |
| WTI | CL 期货和 WTI CFD 分别显示解释；同资产换月不能直接计算窗口涨跌。 |
| 纳斯达克（NASDAQ） | 区分 NDX 指数、NQ 期货和 NAS100 CFD。 |

快照来源、合约、会话变了就不能沿用旧窗口参考。较前收盘/结算必须有明确的前会话参考和不同会话标识；没有证据显示不可用，不用 24 小时前的值冒充前收盘。同样，缺少可用历史基点时不会填 0。现有宏观缓存可回退显示旧值或延迟参考，但不提供源报价时点或窗口涨跌。图中「黄金影子预测」按 5、15、60 分钟单列；输入缺失显示「数据不足」，满足输入但没有独立批准模型时仍是「影子待验证」，不显示方向或概率。

## 部署与故障处理

1. **确认来源。** 逐资产记录用途许可、是否实时、合约标识、单位、交易时段、节假日以及换月规则。优先走合同允许的真实行情转发端；不从公开网页显示值推定可长期储存或实时授权。默认没有外部订阅，不在页面直接接入终端。
2. **准备快照发布器。** 从工作区根目录启动见下例。可从 [示例配置](../../scripts/cross-assets/config.example.json) 复制私有副本（占位符不是行情代码），配置 JSON 的 assets 对象按 DXY、US10Y、XAGUSD、WTI、NASDAQ 填实际可用的任意子集，逐项包含 kind、source、contract；例如 {"assets":{"DXY":{"kind":"CASH_INDEX","source":"approved-source","contract":"verified-index"}}} 只演示结构，不是授权记录。输入为已获准转发工具写到 stdin 的 JSONL。每行是单个已标准化报价，写清 id、value、kind、source、contract、sessionId、session、latency、quoteTimeUtcMs、receivedAtUtcMs、availableAtUtcMs（后三者为 UTC 毫秒，按此顺序递增或相等）。前会话参考使用 reference.basis 为 PREVIOUS_SESSION_CLOSE 或 PREVIOUS_SETTLEMENT，带前会话 ID 和同源同品种价格记录。不确认时段或时延时用 UNKNOWN，不能标成 OPEN/REALTIME。
3. **服务端只读挂载。** 将发布目录而非单个 JSON 文件以只读方式挂载进服务容器，使原子替换产生的新文件可见。配置 ALPHARSIX_CROSS_ASSET_SNAPSHOT 为**容器内绝对路径**，保持 ALPHARSIX_CROSS_ASSET_REALTIME_ENABLED=false。让发布账号写文件，服务进程只读；Linux 跨账号可用 --group-readable 配合专用同组。不要放进公共静态目录。服务器只接收结构为 alpharsix.cross-assets.v1 的合法有限大小快照，忽略或拒绝无法验证的内容，不把过期或非法时间标成实时；现有 viewer/admin 权限可读 GET /api/cross-assets/snapshot，MT5 bridge 凭据不能读取。
4. **隔离验收再决定是否标实时。** 比较供应商实际报价时点、系统收到时间、系统可用时间和当前 generation。只有外部日报/合同与实际数据证据确认实时且开放，再考虑将实时开关置 true。当前显示条件还要求发布批次年龄不超过 120 秒、实时源报价年龄不超过 20 秒；延迟行情只是参考，服务到 30 分钟上限后标过期。未知会话不是休市，关闭显示 CLOSED，迟到或失联显示 STALE/UNKNOWN，而非绿色。重放停更、换源、异常报价，并核对主图和其他服务独立可用。
5. **隔离与排障。** 发布器遇到单条坏输入或单品种异常时记录受限的原因，不将原始上游内容或密钥写到诊断；受影响品种在 ingress.quotes 标为 REJECTED；可保留先前已知价格作 UNKNOWN 参考，不显示时段涨跌或滚动窗口，其他品种继续发布。收到该品种有效新报价后再恢复。全局坏记录没有可信品种归属时仅比对拒绝计数；配置、磁盘或发布失败不是坏行，不能静默吞掉，须查发布器退出与快照时效。接口的 ingress.state 区分 UNCONFIGURED（未配置）、NO_PUBLICATION（无发布）、INVALID_PUBLICATION（产物不能验证）、STALE（发布陈旧）、AVAILABLE（产物可读）。逐品种原因（如 NO_TICK、OUT_OF_ORDER、IDENTITY_MISMATCH）及报价/发布年龄用于定位，缺失年龄为未知；rejectedRows 是有上限的聚合计数，不是逐笔审计。
6. **停止与回退。** 先关闭实时标记并停止发布器；需完全撤掉外部快照时取消路径和部署挂载，再按正常变更流程重载服务。可以保留符合来源许可的独立归档用于审计，不移动历史 K 线或 Tick，不以空快照、修改旧时间戳或重写活跃产物制造新鲜数据。全程无部署真实服务或触碰交易账户的前提。

~~~bash
# 只在已有受限目录和合法归档时执行，示例不代表有已购买来源。
python3 scripts/cross-assets/publish_cross_assets.py \
  --config /srv/private/cross-assets.json \
  --output /srv/private/snapshots/cross-assets.json \
  < /srv/private/approved-cross-assets.jsonl
~~~

长期发布时由部署侧把获准上游的 JSONL 接进同一个发布进程，并监控退出和时钟；这个命令不会自行购买、订阅或连接券商。可选 --archive-dir 应指向受限目录并遵守原供应商留存条件；发布器观察快照不是正式研究训练数据。默认以仅写入者可读的文件权限发布；Linux 部署使用独立服务群组时，可加 `--group-readable` 并核对父目录群组和只读访问范围。

**Windows 专用 MT5 验证方式**：只在专用、已登录且获准的只读终端上使用现有 MetaTrader5 SDK。配置 assets 各项的券商实际 symbol，另设 mt5.terminalPath 为终端绝对路径；在用官方时点与报价对账、确认 SDK 返回 UTC Unix 毫秒之前，不得把 mt5.confirmedUtcEpoch 置 true。先加 --mt5 --once 做一轮小样本，再决定是否以 --mt5 --interval 2 持续采集；不提供密码、不复用实盘交易终端、不调用下单。SDK 当前只读买卖中间价，会话与实时资格始终 UNKNOWN，不能开实时标记来抬高显示等级，也不声称本机已完成真实联调。

## 离线 5 / 15 / 60 分钟对照（历史归档）

> **现状同步（2026-12-19）**：原离线影子对照命令行入口（`alpharsix-research/tools/research_cli.py cross-asset-shadow` 及说明文档 `alpharsix-research/docs/cross_asset_shadow.md`）已随独立因子研究目录在 `b645107` 中移除。实时只读跨资产快照栏与发布器（`scripts/cross-assets/publish_cross_assets.py`、`GET /api/cross-assets/snapshot`）仍保留并正常运行；下方离线对照口径仅保留作方法论参考。

- plan.json 用 cross-asset-shadow-plan-v1，预先登记按 UTC 毫秒的 train、valid、oos 三组 [start,end) 界线（相邻分段至少间隔 60 分钟），固定 5/15/60 分钟阈值 thresholdBp，设定 coverage、maxAgeMs、stepMinutes；默认使用 dollar、rates、silver，可预先选择 energy、equity。正负阈值以内是 FLAT，超过正阈值为 UP，低于负阈值为 DOWN。开发 OOS 不等于独立 HOLDOUT，工具不得输入任何 BLIND/HOLDOUT 材料。
- [归档转换器](../../scripts/cross-assets/export_shadow_peers.py)只把已物理切好的单个开发归档投影为同伴资产 JSONL；指定 `--from-utc`、`--to-utc`、`--archive` 和新 `--output`。输入越过开发窗口会中止，排除无法证明交易时段的报价和 ZN/DX 等代理，来源证据最多为 DELAYED/UNKNOWN。不要用它提升数据等级，也不要让它读取保留区。
- 输入是独立 JSONL，不直接复用页面快照。quote 记录有资产代码、实际报/收/可用时间、价格或 US10Y 名义收益率、来源、合约、会话及 provenance；只有黄金可提供有效双边 bid/ask。可加入已有模型在决策时真实签发并可用的 existing 记录，或已知高风险事件的 event 记录。没有当时产物就报告基准缺失，不事后回算假装是基准输出。利率政策等驱动参考不替换黄金真实标签。
- 特征只使用决策时已经到达且可用的报价。跨源、换合约、越会话、陈旧或时序倒退不拼接；排除高风险窗口和重叠标签，节假日/时段若缺来源证据不替造。模型只在 TRAIN 拟合，VALID 冻结覆盖率门槛，再去开发 OOS 看黄金单独基线、跨资产模型及去掉单个因素后的差异；同数量回顾对比只是诊断，不作为实时策略阈值。
- 样本不足时返回 INSUFFICIENT_DATA。cross-asset-shadow-report-v2 将起止边界内的完整决策网格与间隔窗口另计；事件、重叠、热身或缺报价等不可发情况按原因归档。各模型分别按完整网格和发出前可用样本报告覆盖率，未结算的已发记录计入发出，不充当准确率分母。事后等量诊断仅使用共同可结算样本；报告另有分类、Brier、时段诊断及成对区块不确定性；费用或原生双边证据不全就不给可执行收益。无论结果多好均 active=false、promotionAllowed=false；来源与费用的自填标识未经保管人复核，不替代正式验收。真实授权样本、独立验证、覆盖真实成本的执行口径和实际数据延迟未验收前，不给出“预测胜率”或可交易收益结论。

相关：[行情链路监控](14-AlphaRsiX-行情链路监控.md) · [研究数据准入](07-AlphaRsiX-数据准入与实验预登记.md) · [文档索引](README.md)。
