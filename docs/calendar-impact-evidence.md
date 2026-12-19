# 离线历史事件冲击表

> **现状同步（2026-12-19）**：原离线生成脚本（`alpharsix-research/tools/research_cli.py build-calendar-impact`）已随独立因子研究目录在 `b645107` 中移除；下方文档保留作审阅口径、YAML Schema 及服务端 `ALPHARSIX_CALENDAR_IMPACT_BASELINE` 加载规范的参考。

此工具原只读独立审阅的真实历史日历和券商原生 M1 数据，不接触实盘终端，不下载数据，也不使用 HOLDOUT。测试夹具不是实际证据。缺少可信样本的页面显示“暂无经核验的同品种、同类历史事件样本”。

```bash
uv run --project alpharsix-research --frozen python alpharsix-research/tools/research_cli.py build-calendar-impact \
  --review /private/calendar-review.json --events /private/actual-releases.jsonl \
  --bars-dir /private/broker-m1 --output /private/calendar-impact-baseline.yaml
```

- 审阅 JSON：`schema=alpharsix-calendar-impact-review-v1`、`approved=true`，另有 `reviewId`、`reviewer`、`producer`（不能相同）、`cutoffUtcMs`、`reviewedAtUtcMs`、`eventsSha256`、`bars`。其中 `bars` 是品种到 `{"source":"BROKER_NATIVE_REAL","sha256":"..."}` 的映射。SHA-256 绑定原始字节，不替代真实性核实或保留权限审阅。不得使用模板发布、模拟行情或自我批准。
- 发布时间 JSONL 每行字段：`eventId`、`eventUtcMs`（精确对齐 UTC 分钟，不四舍五入）、`source`（`OFFICIAL_RELEASE` 或 `LICENSED_CALENDAR_ACTUAL`）、`sourceUrl`（来源凭据，不会被访问）、`category`、`currency`、`symbols`。请提供同品种相邻重大事件以便排除窗口干扰；未知类别不统计，但用于邻近事件排除。
- 每品种一个 `SYMBOL.csv`，按 UTC 收盘时间升序，字段 `closeUtcMs,open,high,low,close`。完整观察要求发布前 15 根与发布后 60 根连续 M1，休市、缺口、超过历史截止时间或与其他同品种事件窗口重叠都排除。至少 20 个独立窗口才报告。
- 中位数与 P90 使用发布后 15 分钟及 1 小时最高价减最低价；P90 使用 nearest-rank。双扫率是区间内最高严格高于、最低严格低于发布前 15 分钟范围的比例，不推断触发顺序、止损成交或真实交易胜率。

生成结果是 JSON 兼容的只读 YAML。人工核对后，可显式将 `ALPHARSIX_CALENDAR_IMPACT_BASELINE` 指向受控文件，并将 `ALPHARSIX_CALENDAR_IMPACT_BASELINE_SHA256` 固定为工具打印的文件摘要。应用启动时读取一次；缺少配置、哈希不符、模板事件或审阅日期晚于观察时点/事件时点均不给出历史估计。不会改变 HALT、线上准入或交易行为。本仓库不提供实盘历史数据、默认估计表或默认开启配置。
