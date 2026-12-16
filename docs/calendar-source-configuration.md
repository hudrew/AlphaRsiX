# 财经日历源与兜底规则

新建配置默认依次尝试近期成功推送过原生日历的 MT5、ForexFactory JSON、东方财富适配入口；保留已有配置的手动选源。MT5 桥接日历超过 45 分钟未更新时会试下一个数据源；当 MT5 使用临时切换时，不会持久化覆盖其首选位置。

东方财富公共 HTML 页面不是本服务依赖的 API。需要把已验证可用的机器可读规范化 JSON 地址配置为 `ALPHARSIX_EASTMONEY_CALENDAR_URL`（仅初始化默认配置时），或在现有外部源配置中启用 `EASTMONEY_CALENDAR` 并填写地址。未配置时不发网络请求。数组可直接提供，也可置于 `result.data`、`data` 或 `events`。样例仅定义适配输入，不代表官方原始响应：

```json
{"result":{"data":[{"EVENT_NAME":"Japan CPI","PUBLISH_TIME":"2026-06-18T08:30:00+09:00","CURRENCY":"JPY","IMPORTANCE":"HIGH","ACTUAL_VALUE":"3.5%","FORECAST_VALUE":"3.0%","PREVIOUS_VALUE":"3.1%"}]}}
```

无时区的时间、缺少币种及非 HIGH/MEDIUM/LOW 的重要性均拒绝采纳。当前回归不验证供应商在线接口。

外置规则默认读取 `config/calendar-rules.yaml`，可用 `ALPHARSIX_CALENDAR_RULES` 指向已挂载的规则文件。规则缺失或解析失败使用内建黑窗且不生成央行猜测时刻。实值意外度仅对配置过历史标准差、同单位且已有实值与预期的精确事件名称计算。百分比使用百分点；绝对值支持常用数量后缀。没有历史标准差不会输出 Z 值。

带时刻的年度央行日程来自财经日历配置中列出的官方链接。截至当前配置，BoJ 决议于会后公布，没有固定 UTC 时刻：前端展示日期提示但不生成倒计时或自动黑窗。估算模板从不生成实值/预期，不参与指标方向判定或中止策略。
