# AlphaRsiX 共享项目状态

这是跨 Agent 的**索引与交接入口**，不是自动生成的运行报告。Git 远端、PR、实际测试和验收记录才是现状证据；每次开始工作重新核对，禁止仅凭本文件声称已部署或已验证。

## 共同目标与边界

- AlphaRsiX：八周期行情、研究回放、MT5 工作台、α-Rsi 离线自进化与只读运维控制台。
- **独立 DEMO 研究**：黄金新闻事件三秒顺势试点，与真实交易控制面隔离。仅有代码或离线测试不代表真实 Tester / 模拟盘联调通过。
- 自进化候选必须绑定实际源码、参数和数据版本；独立盲测、成本和可追溯证据不可省略。无可靠证据不承诺盈利。不得用模型或自动化干预实盘。
- 规则唯一入口：[AGENTS.md](AGENTS.md)；生效需求：[Phase 1 v2.2](docs/phase1-requirements-design.md)；专题导航：[v3.0](docs/v3.0/README.md)。

## 快速找模块

| 领域 | 入口 |
|---|---|
| Java 服务与回放 | [alpharsix/pom.xml](alpharsix/pom.xml) |
| Web 看板 | [alpharsix-web/package.json](alpharsix-web/package.json) |
| 自进化 | [Python 协处理器](alpharsix-rsi-agent/README.md) · [总体架构](docs/v3.0/18-AlphaRsiX-AlphaRsi自进化总体架构与Phase1规格说明书.md) · [闭环方案](docs/v3.0/22-AlphaRsiX-AlphaRsi全链路整改与闭环实施方案.md) · [多周期多参数与 AI 双模式方案](docs/v3.0/25-AlphaRsiX-多周期多参数与AI双模式自进化研究方案.md) |
| 黄金新闻研究 | [独立试点](docs/news-event-momentum-pilot.md) · [DEMO EA](scripts/mql5/AlphaRsiNewsDemo/README.md) |
| 验收进度 | [P0 差距与验收跟踪](docs/v3.0/08-AlphaRsiX-P0差距与验收跟踪.md) |

## 当前版本怎么查

在仓库根目录执行：

```bash
python scripts/project-memory/project_memory.py check
```

按变化涉及的模块查看远端分支、PR 和测试记录。控制台不需要 API Key；Agent 无需读取全部历史。若没有本地 checkout，直接用 GitHub 连接器读取 main 的完整 SHA、目标分支和相关 PR。

## 交接位置

- **在途**：独立任务分支 / draft PR，避免多 Agent 同改未提交文件。
- **交付**：对应 PR 的基线、范围、原因、测试证据与待验证项。
- **长期**：仅在权威规格、架构或关键入口改变时更新本索引和相关文档。
- **短期**：本地未推送内容不可跨设备看到；推送任务分支后其他观察者才能发现。禁止写入个人记忆、密钥、公司资料、实盘制品或盲测原始数据。

[完整协作与实时变更检查流程](docs/project-memory.md)。
