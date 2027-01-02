# alpharsix-rsi-agent (α-Rsi Python AI Harness Sidecar)

独立部署的 Python 3.12+ 离线研究与 AI Harness 协处理服务，仅通过本机回环（`127.0.0.1:8095`）与 `alpharsix-server` 通信。

## 核心红线

- **确定性计算与概率推理分离**：归因统计、分桶热力图、BH-FDR 因子挖掘、Stage-0 预筛、四道裁判门、MQL5 词法/AST 静态审计 100% 由确定性 Python 代码执行；LLM 仅消费结构化证据生成假设草案与复盘教训，并保留离线确定性降级模式。
- **物理与逻辑 Fail-Closed 隔离 HOLDOUT**：`holdout_guard.py` 采用白名单 + 关键字黑名单双重拦截，凡包含 `HOLDOUT`、`BLIND`、`FINAL_TEST` 或不在允许集合内的 `dataset_role` 均直接拒绝（403）。
- **零实盘越权**：不直连 MT5 实盘，不自动修改实盘参数或批准上线。

## 模块结构（`src/alpharsix_rsi/`）

| 模块目录 | 核心职责 |
|---|---|
| `api/` | FastAPI 路由拆分：`health_ep.py`、`attribution_ep.py`（归因/诊断/BH-FDR 因子挖掘）、`campaign_ep.py`（Dual-Loop 编排/Reflector）、`verification_ep.py`（Stage-0 预筛/四道门/蒙特卡洛/漂移评估）、`guardrails_ep.py`（MQL5 审计） |
| `agents/` | Dual-Loop 编排器（`orchestrator.py`）、多模型路由工厂（`llm_factory.py`）、节点（`analyst.py` / `strategist.py` 与 `strategist_llm.py` 含历史指纹去重、L2/L3 反事实择优及有界数值目标 `l1_param_targets` / `critic.py` / `reflector.py`）与分层变异器（`mutators/l1_set_mutator.py` 在 `effective_bounds`/`target_param_keys` 内硬裁剪与步长对齐、`l2_dsl_mutator.py`、`l3_slot_mutator.py`） |
| `analytics/` | 确定性量化统计：`bucketing.py`（含 `N/A` 独立分桶与 `extra_features_json` 自动回退）、`diagnostics.py`（MFE 捕获率与出场诊断）、`importance.py`（23 个无量纲因果因子 + Purge/Embargo Discovery/Confirm 双折 + 正交去冗余 + 1D 尾部/对称/中段区间/2D 交互 + 规则级 BH-FDR）、`optuna_search.py`（Optuna TPE 历史引导参数搜索，含连续拒绝惩罚 `[-0.95, -0.01]`、`raw_fitness_score` 优先排序、加速 TPE 预热与完整边界参数向量观测）、`news_event_pilot.py`（黄金事件三秒顺势离线研究试点） |
| `harness/` | 护栏与验证闭环：`context/holdout_guard.py`、`guardrails/mql5_auditor.py`（词法/AST 静态审计与零未来函数检查）、`verification/prescreen.py`（L2/L3 Stage-0 毫秒级反事实预筛）、`verification/gates.py`（四道硬闸门 + Deflated Penalty + 未折损 `raw_fitness_score` 与累计 `N` 折损 `fitness_score` 解耦战役内排序与准入考核 + OOS t-stat/DSR + 成本压力回放 + 跨策略相关性）、`orchestration/memory_store.py`（含中文 n-gram 语义去重） |
| `domain/` | 共享 Pydantic 契约、策略边界与异常定义（对齐仓内 `config/alpha-rsi-factors.yaml` 无量纲因子单一真源） |

## 本机启动与验证（uv）

```powershell
cd alpharsix-rsi-agent
uv sync --extra dev
uv run pytest
uv run ruff check
uv run mypy src
.\start-rsi-agent.ps1
```

## Docker Compose 启动（可选 Profile）

```bash
docker compose --profile rsi up -d alpharsix-rsi-agent
```
