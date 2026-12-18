# AlphaRsiX XAUUSD.s 策略测试器一致性工具

本目录只评估信号，不发送交易或访问账户；`DialogueFactorTester.mq5` 只允许单次 Strategy Tester 运行，不使用图表的历史报价。合成回放及代码编译均不等于券商原始 Tick 验证。

1. 在隔离环境从仓库根目录以已安装的 Java 编译并生成固定夹具和逐事件 Java 参考。输出目录必须不存在。
   ```sh
   mkdir -p /tmp/arx-classes
   javac -d /tmp/arx-classes \
     alpharsix/server/src/main/java/com/quant/alpharsix/server/service/DialogueTickReplay.java \
     scripts/mql5/dialogue-factor/DialogueParityFixture.java
   java -cp /tmp/arx-classes com.quant.alpharsix.server.service.DialogueParityFixture \
     /tmp/arx-fixture 5 10 100 BOTH ALL 1000
   ```
   参数顺序是输出目录、观察秒、结果秒、阈值（USD 分）、方向、价区、报价有效毫秒。示例使用相同毫秒顺序及断档后的重新预热。若规则没有触发覆盖，生成器拒绝输出空基准，不能称为通过。
2. 用独立 MetaEditor 编译 `DialogueFactorTester.mq5`，在不连接实盘的独立 Tester 配置内将 `alpharsix_dialogue_fixture.csv` 放到本地测试代理的 `MQL5/Files`。按相同参数运行单次 Tester（非优化、非云代理）。预编译的冻结版可用一个单独的包装文件，避免手调参数：
   ```mql5
   #define DF_USE_FROZEN_CONFIG 1
   #include "DialogueFactorTester.mq5"
   ```
   此模式要求同目录存在 `DialogueFrozenConfig.mqh`，其中的 `DF_FROZEN_OBSERVATION`、`DF_FROZEN_OUTCOME`、`DF_FROZEN_THRESHOLD_CENTS`、`DF_FROZEN_DIRECTION`、`DF_FROZEN_BAND`、`DF_FROZEN_QUOTE_AGE_MS` 固定。供签署前验真的配置须从待审核冻结规则制作，不是发布包。测试器用固定文件名最小化访问面，每次用干净的独立测试文件目录；失败不会发布半成品。
3. 取回 Tester 生成的 `alpharsix_dialogue_signals.csv`。比较器按原始行号、毫秒时刻、价区、方向和 USD 分阈值逐行相等比较，拒绝空集、重复、乱序、混合阈值和同路径自比。第 1 步使用 `ALL` 时适合烟测；正式审核对该冻结价区生成对应夹具和参考，传入同一价区。
   ```sh
   python3 scripts/mql5/dialogue-factor/verify_dialogue_parity.py \
     /tmp/arx-fixture/expected_signals.csv /path/to/tester/alpharsix_dialogue_signals.csv
   ```
   可加 `--report /tmp/parity-report.json --observation 5 --outcome 10 --quote-age-ms 1000 --band HIGH` 生成**未签署、仅比较 CSV**的证据文件；此例要求两个 CSV 都只包含同一冻结区间 HIGH。比较器不证明候选流来自真实 Tester，不能单独用作审核或发布凭证。必须独立保管并核对运行的 Tester 来源、冻结配置和编译证据后，由授权复核方签署正式包。不要给手写、拷贝或从参考生成的候选 CSV 签署正式批准。
