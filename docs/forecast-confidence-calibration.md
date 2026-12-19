# 预测置信度离线校准（仅供审阅）

> **现状同步（2026-12-19）**：原离线拟合脚本（`alpharsix-research/tools/research_cli.py fit-forecast-confidence`）已随独立因子研究目录在 `b645107` 中移除；本文保留作校准口径与审核 YAML 结构参考。

没有经过独立复核的真实样本外（OOS）数据时，不应生成校准表。该工具不读取 MT5 账户、不读取封存 HOLDOUT、不修改 FSM 或生产配置，也不接受在线统计结果直接作为校准证据。生成的 YAML 固定为 `active: false`，没有生产自动加载路径。

```bash
uv run --project alpharsix-research --frozen python alpharsix-research/tools/research_cli.py fit-forecast-confidence \
  --review-manifest /private/review.json \
  --observations /private/observations.jsonl \
  --output /private/forecast-confidence-review.yaml \
  --write-review-artifact
```

独立复核人应在团队流程中核查券商原生实时报价来源、预测确在结果发生前冻结、已验证成本、品种/模型/置信度版本及窗口隔离。复核 JSON 声明不是数字签名；脚本检查复核人与数据制作者不同及证据的精确 SHA-256，不能自行证明两人的身份或数据真实性。不得用模板、模拟 Tick 或测试夹具冒充验收证据。

- 复核文档字段：`schema: alpharsix-confidence-oos-review-v1`、`split: OOS`、`source: BROKER_NATIVE_REAL`、`approved: true`、`reviewer`、`producer`、`reviewId`、`reviewedAtUtcMs`、`observationsSha256`、`symbol`、`modelSource`、`confidenceSource`、`horizonMs`、`trainUtcMs`、`oosUtcMs`、`holdoutUtcMs`。各窗口为 UTC 毫秒的双元素边界数组；训练、拟合 OOS、保留 HOLDOUT 之间须隔开至少一个完整评估窗口。
- JSONL 每行仅一份已结算预测：`forecastId`（64 位小写十六进制）、`createdAtUtcMs`、`maturityUtcMs`、`confidence`（0～1）、`hit`（布尔，基于含成本方向）、`costVerified: true`、`source: BROKER_NATIVE_REAL`、`symbol`、`modelSource` 与 `confidenceSource`。同一次拟合只接受一个品种、模型、置信度算法及固定评估窗口；同一预测不能重复，观察窗不能重叠。工具只需要 HOLDOUT 的隔离边界，不需要其文件或结果。

以置信度十分位分桶，使用样本数加权的等距回归（PAVA）。至少 3 个桶，每桶至少 20 条，纳入拟合的总样本至少 100 条；没有样本支撑的桶不外推。表中保留原始命中数、样本数及证据哈希。以上只是计算门槛，不等于上线验收。启用任何校准，仍应在另一段未见数据上验证相对基线的可靠性后另行评审。
