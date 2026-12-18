# AlphaRsiX 黄金资讯与新闻源

黄金资讯给 XAUUSD 研判提供可核对的出处，不是行情源、经济日历同步器或交易信号。接入、停用、断源、预算暂停均不修改 MT5 控制、HALT、已有行情发布或研究准入。

## 操作入口

- **看资讯**：工作台与监控 → 财经日历 → 黄金资讯（`/calendar?tab=news`）。优先核对来源、原文发布时间、系统收到时间与原文链接；前两种时间不能互换。社交消息只表示相应账户或频道发布了该消息，不表示官方确认。
- **管理新闻源**：引擎与策略配置 → 外部数据源与通道 → 新闻源（`/external-sources?tab=news`）。由管理员新增来源，填写来源参数、筛选与限制，保存后可在停用状态测试；确认许可和配额后才启用。保存配置、连接检测与实际同步是不同动作。返回列表再读已保存的配置，不使用浏览器缓存决定启用状态。

## 管理员首次启动

1. NEWS 使用现有控制面 PostgreSQL（开启 `ALPHARSIX_DB_ENABLED=true`，保留原持久卷）。启动后由普通业务库的 Flyway 应用新闻表迁移，不使用研究数据库，也不回写研究目录。数据库不可用时只标明不可用，不以默认配置覆盖原值。
2. 在管理页先建停用来源，公开订阅只使用配置批准的域名。测试连接与手动同步只在获准范围运行；对付费接口，测试也可能计入用量。保存成功后再决定是否开启独立的自动同步（`ALPHARSIX_NEWS_SYNC_ENABLED`，默认关闭）。
3. X、Telegram 额外受部署开关 `ALPHARSIX_NEWS_SOCIAL_ENABLED` 控制，默认关闭。先在服务端配置名为 `ALPHARSIX_NEWS_CREDENTIAL_[A-Z0-9_]+` 的环境变量，再在页面填写变量名 `credentialRef` 与批准记录引用 `authorizationRef`；不要在页面里粘贴 Token。Telegram 使用数字 Chat ID，每个获准会话使用独占的专用 Bot 凭据，不和其他轮询程序或 webhook 共用。只读性和数据可见范围须上线前实测。连接测试调用 Bot 的身份接口（getMe）；只能说明凭据连接成功，指定群/频道权限仍须核对实际收到且通过授权匹配的更新。
4. 每个 X 源设日、月请求上限；自动、手动、连接测试与失败请求都应计入，不把系统计数当供应商账单。保留期限独立于配置：公共资讯默认 30 天；X、Telegram 默认且最多 1 天。上游许可更严时以更严的限制为准；不确定则保持关闭。

## 来源与资格

| 来源 | 先配置什么 | 接入边界 |
|---|---|---|
| Fed、BLS | 从[美联储 RSS](https://www.federalreserve.gov/feeds/feeds.htm)和[美国劳工统计局 RSS](https://www.bls.gov/feed/)选订阅；候选为[货币政策](https://www.federalreserve.gov/feeds/press_monetary.xml)、[CPI](https://www.bls.gov/feed/cpi.rss)和[非农](https://www.bls.gov/feed/empsit.rss) | 官方新闻可作为原始出处；保留合规展示字段与链接，不承诺秒级更新 |
| 国家统计局 | 按[官方 RSS 目录](https://www.stats.gov.cn/wzgl/rss/)选择订阅。类型为 `CN_NBS_RSS`，预设[最新发布](https://www.stats.gov.cn/sj/zxfb/rss.xml)和[数据解读](https://www.stats.gov.cn/sj/sjjd/rss.xml)，分别启停 | 免费中文宏观数据自动同步，和黄金直接报价、秒级快讯分开看。为此官方域名允许读取有界的大订阅，仅解析前 100 条元数据，正文不落库；没有明确时区的时间显示未知。 |
| 人民银行、上海黄金交易所 | [人民银行公告](https://www.pbc.gov.cn/goutongjiaoliu/113456/113469/index.html) · [上金所公告](https://www.sge.com.cn/jjsnotice) | 首版仅提供免费官方原站入口，不抓网页，也不显示已自动同步。 |
| 自定义公共 RSS | 填已获准的 HTTPS 订阅，部署侧用 `ALPHARSIX_NEWS_RSS_HOSTS` 逐个允许该主机后才可同步 | 公开可浏览不是全文聚合或永久保存许可；访问失败时核对域名、出网和返回格式，不放开内网地址 |
| X 博主 | 先核对[官方账号发文接口](https://developer.x.com/apitools/api?endpoint=%2F2%2Fusers%2F%7Bid%7D%2Ftweets&method=get)、凭据、数字账号 ID、配额与[展示政策](https://docs.x.com/developer-terms/policy) | 仅获准公开账户。帖文只在单次抓取期间用于关键词判断，不持久化；成功获取后替换有限的可见窗口，最多保留 1 天的获准元数据。计费与停止边界按 [X API 用量说明](https://docs.x.com/x-api/getting-started/pricing)核实 |
| Telegram | 先核对[Bot API](https://core.telegram.org/bots/api)、管理员批准和[内容条款](https://telegram.org/tos/content-licensing)；仅使用专用 Bot 及获准来源 | 不接个人账号、私聊或任意频道历史。只收获准、匹配来源的新消息，社交资讯仅管理员可见；不保留授权前、受保护或转发内容。私有群/频道消息没有公共原文链接时保留空值，不猜测私链；机器人可能不能看到群内全部消息，不作为完整归档 |
| 金十数据 | 无供应商授权时使用[金十快讯原站](https://flash.jin10.com/) | [官方公告](https://www.jin10.com/example/jin10.com.html)说明旧免费引用页及关联接口停止；不将原站入口标成自动快讯 |
| 授权付费源 | [LSEG News Service](https://developers.lseg.com/en/product/news) 等可对照采购与授权；未确认前只留官网入口 | 普通网页/App 会员不等于接口、转载、内部存储或分发授权。不尝试未公开或未授权的私有接口 |

**原站入口不抓取内容，不产生自动新闻。** 来源授权不明确时不要启用；需要按合同复核显示字段、可见范围、留存期限和撤权要求。社交内容不进入 AI 摘要、研究数据或下单链路。

## 预测市场与概率参考（代码接入；真实联调待验收）

预测市场与新闻源在同一配置页保存，但在黄金资讯旁单列「预测市场」，不混进快讯或标成官方新闻。只作市场观察，不自动发现市场、不连钱包或交易账号、不需要交易凭据、不提供下注或订单入口，也不绕过地区或访问限制。

| 类型 | 在页面配置什么 | 如何解释 |
|---|---|---|
| Polymarket | `POLYMARKET`，手工填写经核对的黄金涨跌市场 slug（市场唯一短名）。仅调用[官方市场查询](https://docs.polymarket.com/api-reference/markets/get-market-by-slug)：`GET https://gamma-api.polymarket.com/markets/slug/{slug}`。 | 展示上游原始结果名称及其挂牌报价，不视为 XAUUSD 涨跌概率；不接股票或其他非黄金市场。 |
| Kalshi | `KALSHI`，手工填写经核对的黄金合约 ticker（市场代码）。仅调用[官方市场查询](https://docs.kalshi.com/api-reference/market/get-market)：`GET https://external-api.kalshi.com/trade-api/v2/markets/{ticker}`；从[官方商品分类](https://kalshi.com/category/commodities)查找合约。 | 只有 Yes 和 No 两侧均有有效买卖报价，且未过期，才分别展示中间价；否则不展示有效报价。Yes/No 取决于合约阈值和结算条件，不重命名为黄金「上涨/下跌」。 |
| 其他参考链接 | `PREDICTION_LINK`，管理员保存名称与原站 HTTPS 链接。提供下列原站入口，不自动导入内容。 | 不显示本系统已同步，也不把参考页的含义投射到黄金报价。 |

**三个链接型预设**：[CME FedWatch](https://www.cmegroup.com/markets/interest-rates/cme-fedwatch-tool.html) 展示利率预期，不是黄金涨跌合约；如后续拟订阅，可单独评估其[官方 FedWatch API](https://www.cmegroup.com/market-data/market-data-api/fedwatch-api.html) 的付费授权。[Metaculus](https://www.metaculus.com/) 是社区预测，不保证有实时黄金题目。[Manifold](https://manifold.markets/) 在此只作为虚拟币预测参考，即使存在[官方 API](https://docs.manifold.markets/api)，本系统也不自动导入。

阅读报价前先核对问题原文、结果名称、行权阈值或参考值、截止时间（带时区）、结算数据来源与规则。页面显示上游报价时间（如果提供）及系统收到时间；截止不等于已经结算。合约的 OPEN/CLOSED/UNKNOWN 和报价的 FRESH/STALE/UNAVAILABLE 是两个状态。仅已成功同步且符合时效条件的数字可见；预测源同步失败即隐藏旧报价，单做一次连接测试不恢复数字。每源只保留最新快照，不形成盘口历史。不同标的、时间窗、阈值、报价类型不互换，不把两家合成一个「黄金上涨概率」。买卖价缺失、价格异常、状态未知或同步失败时展示不可用/过期，不补零、不填 50%，不送往行情指标、研究因子或 MT5。

定向验收使用离线夹具覆盖合法黄金市场、股票或无关 ticker/slug 拒绝、买卖价缺失、截止或已关闭、网络失败及链接权限。实际启用前还要用平台原页核对同市场规则和时间；离线用例不代表真实连接、部署或正式报价验收。

## 重启、故障和恢复

- “已保存”只指服务端确认持久化成功。启停、别名和筛选不依赖浏览器；应给数据库持久卷和相关密钥配置做备份，不要把 Token 写进 Git、导出文件、运行日志或文档。换环境恢复时同时核对凭据引用、可见权限与上游授权；备份成功不是恢复证据。
- 连通测试或同步成功不代表上游有更新。核对页面最后一次成功同步、最近某条的上游发布时间与系统收到时间。若无条目，先查账号/频道、筛选和来源是否真的发布过；权限错误先修授权，限流或预算暂停先核对供应商限制，别反复点同步。旧条目可见也不能证明来源当前正常。
- 从单一来源切换或暂停：先停止该源同步，查来源状态和授权；不要为绕过限流或授权失败把地址换成非官方接口。数据库失联时先恢复存储，不要删除卷来消除故障。重启后应按保存的进度继续，不承诺补回平台已丢弃的历史。

## 接口与回退

- `GET /api/news/items` 返回 `items`（资讯）、`predictions`（行情快照）、`links`（原站入口）与经过角色过滤的 `statuses`。预测条目带 `market`：结果标签、两侧原报价或中间价、截止时间、上游时间、状态；未知值为 null。金额仅在报价可用时返回，浏览器查询此接口不会触发外部拉取。关键字、来源、类型、语言、日期及权限条件在数据库分页前统一过滤。使用返回的 nextCursor 继续读取相同筛选结果；筛选或权限变更则从首页开始，游标不代表登录或授权。X 搜索只覆盖获准落库的元数据，不搜索未落库帖文。
- `GET /api/news/sources`、`PUT /api/news/sources/{id}`、`DELETE /api/news/sources/{id}?version=...`、`POST /api/news/sources/{id}/test` 和 `POST /api/news/sources/{id}/sync` 都由管理员操作。创建版本为 0，修改和删除提交上次读取的版本；冲突后重新读取，而不是覆盖新设置。
- 需要停用时，先禁用来源或关闭自动同步。可回退应用版本但保留 PostgreSQL 持久卷与既有迁移历史，不通过删除表或重置 Flyway 恢复。操作时不触碰行情与 MT5 环境。

## 验收证据

| 环节 | 记录什么 |
|---|---|
| 页面与存储 | 记录改动前后的来源版本；换浏览器、重启应用或以同持久卷重建应用后设置一致；模拟保存失败不覆盖旧配置；以普通权限核对不可编辑、无凭据回显 |
| 模拟接入 | 模拟重复数据、迟到、不带发布时间、401/403、429 和超时；核对去重、源状态、同源退避和相邻来源继续工作；分别记录测试、同步、预算与重启行为 |
| 真实联调 | Fed、BLS、国家统计局等自动源逐条比对原文、系统首次收到时间和显示结果；核对人民银行和上金所仅为官网入口；社交、金十和付费源启用前核验权限与条款，启用后再记录真实延迟、限额、撤权与删除处理 |
| 发布 | 代码合入、离线验证、部署、真源联调分别记录；不能用模拟夹具证明已收到了真实快讯，也不能用免费官方源证明社交和付费能力已开通 |

更多：[文档索引](README.md) · [行情链路监控](14-AlphaRsiX-行情链路监控.md)。
