# Webhook URL 升级与行情源默认配置

## PostgreSQL Webhook URL 升级

V4 新写入的字面量 URL 必须用持久主密钥加密；使用环境变量引用的 URL 不需要迁移。旧数据库的明文 URL 保持可读，常规读取不加锁、不回填。此兼容状态不是加密完成。

维护窗口先确认目标为控制面数据库、备份完成且 Flyway 已应用 V4。停止旧版本和其他 Webhook 配置写入；将 `ALPHARSIX_CONFIG_SECRET_KEY` 设为应用运行时使用的同一持久密钥。如果服务器原先使用持久密钥文件，值必须与那个文件一致。不要生成新密钥覆盖已有密钥，不要在命令行、日志或聊天中传递密钥。命令从环境读取 `ALPHARSIX_DB_URL`、`ALPHARSIX_DB_USER`、`ALPHARSIX_DB_PASSWORD`，不启动 HTTP 服务、不发送通知：

```sh
java -jar alpharsix-server.jar --webhook-url-migration --check
java -jar alpharsix-server.jar --webhook-url-migration --apply
java -jar alpharsix-server.jar --webhook-url-migration --check
```

`--check` 不修改数据库，输出待迁移行数并校验已加密的通知凭据。仅在正确密钥和数据库确认后执行 `--apply`。它在一个事务内迁移，最终待迁移行数应为 0。密钥不匹配时不会改任何 URL；停下来核对原密钥。若旧凭据由非持久回退密钥保存，需要先通过现有管理流程逐项改用受管环境变量或在正确密钥下重新录入并验证，不要通过删除凭据强行通过。迁移后用同一密钥启动新版本；旧应用版本不会读取加密列，不可直接用它回滚。数据库旧备份及既有 YAML 镜像不因这次迁移自动清除，请继续限制访问。

## K 线源

随仓库提供的默认主源恢复为东方财富直连；Yahoo 保留为可选备源，自动健康巡检仍由环境自行开启。已部署如挂载了自定义配置，需检查实际的 `activeSourceId`，不会被代码自动重写。先验证 XAUUSD 的最近 K 线时间及故障切换，再决定是否启用定时巡检；不要用模拟数据作为外部链路验收。
