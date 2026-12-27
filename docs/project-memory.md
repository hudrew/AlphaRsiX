# 多 Agent 项目记忆与协作

目标：Codex、ChatGPT、Gemini / Antigravity 在各自的授权环境下读取同一份 AlphaRsiX 项目状态，并在另一个代理推送后及时发现变化。不新建数据库、不调用 LLM、不依赖聊天记录、不启用收费 CI，也不自动改仓库。

## 1. 权威来源

- [AGENTS.md](../AGENTS.md)：开发、数据、安全与验收规则。
- [PROJECT_STATE.md](../PROJECT_STATE.md)：简洁项目索引与交接入口。
- Git 分支 / commit / PR：具体改动与审查，含未合并工作；正式事实以 main 与证据为准。
- 设计与验收的细节留在对应既有文档；不要重复粘贴整篇。

仓库是共享技术记录，不是个人 Agent 私有记忆。只提交获准公开的项目技术信息；不得提交账户资料、凭据、原始聊天、公司敏感内容、实盘或 HOLDOUT 数据。

## 2. 开工与恢复

在仓库根目录（Windows PowerShell 用 `python` 或 `py -3`，Linux / WSL 用 `python3`）执行：

```bash
python scripts/project-memory/project_memory.py check
git status --short
```

check 直接向 origin 查询远端 heads，对照本地远端跟踪引用；显示当前 HEAD、分支、工作区是否有未提交内容、远端 main SHA 与变化列表。它**不 fetch、不 pull、不写工作区、不发送通知，不向任何模型提交数据**。远端不可达时明确失败，不能把旧引用视为当前远端。

发现变化后：
1. 如果需要，可在确认工作区后执行 `git fetch --no-tags origin`，只更新 Git 元数据；需要更新工作分支时自行评估冲突，勿自动覆盖其他人的修改。
2. 阅读相关远端 commit / PR；与任务无关的文件不读取。查看远端状态文件可使用 `git show origin/main:PROJECT_STATE.md`，前提是 fetch 已成功。
3. 开独立任务分支，声明目标、基线 SHA 与可能涉及目录；在途工作可通过 draft PR 提供可见交接。避免多个 Agent 同时改一个不可分割的模块。
4. 云端 Agent 无本地仓库时，用 GitHub 连接器查 main SHA、目标分支、相关 PR；同样只读取相关差异。

## 3. 持续发现更新（不消耗模型额度）

```bash
python scripts/project-memory/project_memory.py watch --interval 30
```

首次显示快照与本地跟踪引用差异；后续每 30 秒查询远端，只打印新增、移动或删除的分支。断网报错后保留最后一次成功快照并重试；按 Ctrl+C 停止。默认每 30 秒，最短 10 秒；限制显示条数可加 `--limit 20`。轮询只在进程运行期间有效，不要求开启 GitHub Actions。

这是近实时（非零延迟）**变更检测**，不能自动唤醒封闭的 ChatGPT / Gemini App；客户端需要实际运行监听器或获得官方支持的事件接入才能主动感知。可让终端中的 Agent 先看一次 check / watch 的输出，再读取相关 PR；只有获准配置并实际验证的事件订阅才算自动通知。未推送的本机修改、仅更新 PR 文本且未改分支、已创建又在两次轮询之间删除的分支不会被该监听器捕获；重要交接以已提交任务分支和 PR 为准。

## 4. 交付协议（放入 PR 正文）

```markdown
### 交接
- 基线 main SHA / 任务分支：
- 目标与改动原因：
- 改动范围与关键文件：
- 已验证（命令、结果）：
- 未验证 / 阻塞 / 风险：
- 下一步与回退点：
```

更新对应的 PR 而非每个 Agent 都重写同一个动态状态文件。只有长期架构或入口变化才更新 PROJECT_STATE.md 与权威说明，减少合并冲突与 Token 消耗。未提交、未推送、测试未跑、已合并、已部署和真实端到端验证必须分别标明。提交/合并仍遵循用户授权与仓库规则。

## 5. 验证与停止

```bash
python -m unittest discover -s scripts/project-memory/tests -v
git diff --check
```

单元/集成测试使用本地临时 bare Git 远端，验证分支变化、重复轮询、脱网失败与不修改本地工作区。不安装后台服务、不新增权限，退出监听进程即可停止。
