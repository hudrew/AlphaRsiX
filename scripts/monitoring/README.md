# AlphaRsiX 独立运维探活

这是自愿开启的只读工具。在与 AlphaRsiX **不同的主机**上运行，才能在应用主机宕机或网络失联时仍有代码负责报障。请通过已有私网或端口转发访问健康端点，不要为监控开放公网 8088/8089 端口，也不要修改鉴权。仓库默认不启动、不配置收件人、不发送通知。

## 先做一次只读检查

在监控主机上假设已将 Admin、Dashboard 的健康端口分别安全转发到本机 18089、18088：

```sh
python3 scripts/monitoring/watchdog.py \
  --admin-url http://127.0.0.1:18089/actuator/health \
  --edge-url http://127.0.0.1:18088/actuator/health \
  --once
```

`--once` 每条路径输出一行 JSON，任一路失败退出 1，即使设置了 Webhook 也不会发送。两路都必须返回 HTTP 200 且 JSON 的 `status` 等于 `UP`。Admin 路径直接验证后端响应；Dashboard 路径经 Nginx 验证反向代理与后端链路，不代表前端页面、数据库可写、行情新鲜或 MT5 已连接。两路一起报异常时优先排查应用主机、共享网络或后端，不应把它们当作两个独立故障。

## 连续运行与通知

确认 `--once` 后移除该参数。默认每 30 秒检查两条路径，每次网络操作超时 3 秒；连续 3 次失败发出 `DOWN`，连续 2 次恢复发出 `RECOVERED`。正常启动不会发恢复通知，持续异常不会重复发。可用 `--interval`、`--timeout`、`--failure-threshold`、`--recovery-threshold` 调整，短于检查耗时的周期不会重叠执行。计数存内存，重启后重新积累。

建议由监控主机的现有进程监管器启动，并收集 stdout JSONL。需要推送时，由管理员用本机保密环境变量 `ALPHARSIX_WATCHDOG_WEBHOOK` 配置**接受通用 JSON 的 HTTPS 接收器**（不假设企业微信或飞书可直接接收）。使用 POST 传送 `check`、`state`、`reason`、`utc`，不会发送 URL、响应内容、账户、配置或密钥。不使用继承的代理、不跟随重定向。接收端 2xx 表示接收成功，不代表最终送达个人；可重试失败最多尝试三次，失败后本地记录 `DELIVERY_FAILED`，无永久重试队列。若需要防止监控主机自己静默停止，另用独立的服务存活监控检查这个进程。

工具不重启服务，不控制 MT5、开仓或 EA。仅需 Python 3.9+ 标准库。运行离线回归（本机临时 HTTP 服务器，Webhook 通过测试替身模拟）：

```sh
python3 -m unittest discover -s scripts/monitoring -p 'test_*.py'
```
