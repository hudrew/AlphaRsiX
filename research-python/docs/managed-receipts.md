# 托管研究：登记与回执完整性

先迁移研究数据库到 V8，再更新开发执行器。新实验由受信任的登记方在绑定 `dataset_version` 与 `plan_sha` 时填写 `ah.experiment.symbols`，内容必须来自同一已校验数据清单的计划；黄金单品种使用 `ARRAY['XAUUSD']`。旧登记默认保留 EURUSD、GBPJPY、USDJPY、XAUUSD。数据库根据登记校验结果键，不用工作器报送的品种反推登记。执行器仍不接受 HOLDOUT。

开发执行器完成计算后，验证固定输出文件集合和清单条目均无缺漏或多余，再逐个验证本地文件的 SHA-256；拒绝符号链接、非普通文件和重复清单键。检查通过后，仅提交已校验字节解码出的 JSON 摘要，不传输 Parquet 等原始制品。服务端会从受限挂载复核 `manifest.json` 和 `checksums.json`，逐文件校验制品并绑定租约。

PostgreSQL 对收到的规范化 JSONB 摘要独立计算并约束摘要 SHA-256，用于相同回执的幂等和存储一致性。常规发布再次验证已封存目录并核对登记。使用独立封存方的额外签收流程见 [独立制品验真](independent-artifact-store.md)。
