# alpharsix-rsi-agent (α-Rsi Python AI Harness Sidecar)

独立部署的 Python 3.12 离线研究与 AI Harness 协处理服务，仅通过本机回环（`127.0.0.1:8095`）与 `alpharsix-server` 通信。

## 核心红线
- **确定性计算与概率推理分离**：归因统计、分桶热力图、四道裁判门、MQL5 静态审计 100% 由确定性 Python 代码执行；LLM 仅消费结构化证据生成假设草案。
- **物理隔离 HOLDOUT**：`HoldoutAccessDenied` 在数据入口强制拦截任何 `dataset_role == "HOLDOUT"` 数据。
- **零实盘越权**：不直连 MT5 实盘，不自动修改实盘参数。

## 本机启动（uv）

```powershell
cd alpharsix-rsi-agent
uv sync --extra dev
uv run pytest
.\start-rsi-agent.ps1
```

## Docker Compose 启动（可选 Profile）

```bash
docker compose --profile rsi up -d alpharsix-rsi-agent
```
