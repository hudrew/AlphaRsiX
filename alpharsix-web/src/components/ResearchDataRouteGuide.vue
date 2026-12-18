<template>
  <section class="route-guide" :aria-labelledby="guideId">
    <header class="guide-header">
      <div>
        <h3 :id="guideId">训练数据准备</h3>
        <p>先选来源，再在终端准备数据。这里仅提供指引和命令示例。</p>
      </div>
      <a class="guide-link" :href="docs.admission" target="_blank" rel="noopener noreferrer">查看准入手册 ↗</a>
    </header>

    <fieldset class="route-fieldset">
      <legend>数据路线</legend>
      <div class="route-options">
        <label v-for="option in routes" :key="option.id" class="route-option">
          <input v-model="route" type="radio" :name="guideId + '-route'" :value="option.id">
          <span><strong>{{ option.label }}</strong><small>{{ option.hint }}</small></span>
        </label>
      </div>
    </fieldset>

    <div class="source-choice">
      <label :for="guideId + '-source'">{{ route === 'A' ? '外部数据源' : 'MT5 导出方式' }}</label>
      <select :id="guideId + '-source'" v-model="source" class="source-select">
        <option v-for="key in activeRoute.sources" :key="key" :value="key">{{ sources[key].label }}</option>
      </select>
      <span class="clock-pill">{{ current.clockLabel }}</span>
      <span class="clock-pill">XAUUSD 示例</span>
    </div>

    <p class="source-note">{{ current.hint }}</p>
    <p v-if="route === 'B'" class="source-note"><strong>先试 5 分钟。</strong> 确认报价、时钟和终端负载后再扩大范围。</p>

    <ol class="steps">
      <li>
        <details class="guide-step">
          <summary>{{ current.firstStep }}</summary>
          <p>{{ current.commandHint }}</p>
          <p v-if="current.docs"><a class="guide-link" :href="current.docs" target="_blank" rel="noopener noreferrer">打开独立终端操作说明 ↗</a></p>
          <pre tabindex="0" :aria-label="current.copyLabel + '示例'"><code>{{ current.command }}</code></pre>
          <el-button size="small" @click="copyCommand(current.command, current.copyLabel)">{{ current.copyLabel }}</el-button>
        </details>
      </li>
      <li>
        <details class="guide-step">
          <summary>审计报价并分区</summary>
          <p>已有完整归档可从这一步开始。替换本机路径、已核实的合约与许可引用，以及 TRAIN / HOLDOUT 的 UTC 边界。两份目录必须在仓库外且不能互相包含。</p>
          <pre tabindex="0" aria-label="分区命令示例"><code>{{ partition }}</code></pre>
          <el-button size="small" @click="copyCommand(partition, '复制分区命令')">复制分区命令</el-button>
        </details>
      </li>
      <li><strong>复核、独立签名和 DEV 打包。</strong> 由登记人核查许可、规格和成本；只把已对账的开发回放打包。不要在网页提交私钥、券商凭据或 HOLDOUT 数据。</li>
      <li><strong>登记并审批实验。</strong> 在下方刷新任务、选择已登记实验，再点「重新检查数据」。仍以原有就绪检查为准。</li>
    </ol>
    <p v-if="copyMessage" class="copy-message" role="status">{{ copyMessage }}</p>
  </section>
</template>

<script setup lang="ts">
import { computed, ref, useId } from 'vue';

type Route = 'A' | 'B';
type Source = 'dukascopy' | 'exness' | 'generic_utc' | 'mt5_throttled_python' | 'mt5_mql5_readonly';
type SourceGuide = {
  label: string;
  inputRoute: string;
  clock: string;
  clockLabel: string;
  hint: string;
  firstStep: string;
  commandHint: string;
  command: string;
  copyLabel: string;
  docs?: string;
};

const guideId = useId();
const docs = {
  admission: 'https://github.com/hudrew/AlphaRsiX/blob/main/docs/training-tick-admission.md',
  portable: 'https://github.com/hudrew/AlphaRsiX/tree/main/scripts/mt5-tick-exporter',
};
const routes: { id: Route; label: string; hint: string; sources: Source[] }[] = [
  { id: 'A', label: '路线 A · 外部行情', hint: '无需运行 MT5', sources: ['dukascopy', 'exness', 'generic_utc'] },
  { id: 'B', label: '路线 B · MT5 券商行情', hint: '本机独立只读终端', sources: ['mt5_throttled_python', 'mt5_mql5_readonly'] },
];

function bash(...lines: string[]) {
  return lines.join(' \\\n  ');
}
function archive(provider: 'exness' | 'generic_utc', input: string) {
  return bash('uv run --project alpharsix-research --frozen python alpharsix-research/tools/research_cli.py fetch-ticks --route ' + provider + ' --symbol XAUUSD',
    '--broker-symbol "$BROKER_SYMBOL" --input "$' + input + '" --out-dir "$RAW"');
}

const sources: Record<Source, SourceGuide> = {
  dukascopy: {
    label: 'Dukascopy', inputRoute: 'external_dukascopy', clock: 'UTC', clockLabel: 'UTC',
    hint: '按小时限流归档。先确认数据使用许可；外部报价不等于你的 MT5 券商报价。',
    firstStep: '在终端准备归档',
    commandHint: '在仓库根目录的 Bash / WSL 中执行。先设置 RAW、FROM_UTC 和 TO_UTC，时间用带 Z 的 UTC 值。',
    command: bash('uv run --project alpharsix-research --frozen python alpharsix-research/tools/research_cli.py fetch-ticks --route dukascopy --symbol XAUUSD',
      '--start "$FROM_UTC" --end "$TO_UTC" --rate-limit-ms 200 --out-dir "$RAW"'),
    copyLabel: '复制归档命令',
  },
  exness: {
    label: 'Exness', inputRoute: 'external_exness', clock: 'UTC', clockLabel: 'UTC',
    hint: '先从已授权来源取得月度 ZIP / CSV；这里不从网页下载。',
    firstStep: '在终端校验并归档',
    commandHint: '在仓库根目录的 Bash / WSL 中执行。ARCHIVE_INPUT 指向本地归档，RAW 为新的输出目录。',
    command: archive('exness', 'ARCHIVE_INPUT'),
    copyLabel: '复制归档命令',
  },
  generic_utc: {
    label: '通用 UTC CSV', inputRoute: 'external_generic_utc', clock: 'UTC', clockLabel: 'UTC',
    hint: '使用已获许可的 timestamp,bid,ask 双边报价，时间应明确为 UTC。',
    firstStep: '在终端校验并归档',
    commandHint: '在仓库根目录的 Bash / WSL 中执行。CSV_INPUT 指向本地 CSV，RAW 为新的输出目录。',
    command: archive('generic_utc', 'CSV_INPUT'),
    copyLabel: '复制归档命令',
  },
  mt5_throttled_python: {
    label: 'Python 独立终端', inputRoute: 'mt5_throttled_python', clock: '"$BROKER_CLOCK"', clockLabel: '券商服务器时钟',
    hint: '使用已配置投资者只读账户的 /portable 终端，不连接日常交易实例。按实测核对 Python SDK 券商时钟：US_DST_EET、EU_DST_EET 或 UTC。',
    firstStep: '在 Windows 导出小样本',
    commandHint: '在仓库根目录的 PowerShell 中执行。先设置专用终端、Python、输出目录、已核实的 $BrokerClock 和已授权的 UTC 窗口，首次将 EndUtc 设为 StartUtc 后 5 分钟。',
    command: [
      '.\\scripts\\mt5-tick-exporter\\run_low_priority.ps1 -TerminalPath $Mt5Terminal',
      '-PythonPath $ResearchPython -Venue "Bybit-Live-2" -Symbol "XAUUSD" -BrokerSymbol "XAUUSD.s"',
      '-Start $StartUtc -End $EndUtc -Clock $BrokerClock -OutDir $Raw -ChunkHours 1 -SleepMs 300',
    ].join(' ' + String.fromCharCode(96) + '\n  '),
    copyLabel: '复制小样本导出命令', docs: docs.portable,
  },
  mt5_mql5_readonly: {
    label: 'MQL5 只读脚本', inputRoute: 'mt5_mql5_readonly', clock: '"$BROKER_CLOCK"', clockLabel: '券商服务器时钟',
    hint: '现有脚本用于 Bybit-Live-2 / XAUUSD.s。两种导出方式均须核实源时钟，不能假设为 UTC。',
    firstStep: '换算时间后手动运行脚本',
    commandHint: '先设置已核实的 BROKER_CLOCK、训练窗和更早的成交窗。此命令只换算时间，不运行 MT5。再把结果填入独立终端中的 AlpharsixExportTrain.mq5；首次建议 5 分钟和 ChunkMinutes=5。',
    command: bash('uv run --project alpharsix-research --frozen python alpharsix-research/tools/research_cli.py export-mt5-train bounds --clock "$BROKER_CLOCK"',
      '--train-start "$FROM_UTC" --train-end "$TO_UTC"',
      '--deals-start "$DEALS_FROM_UTC" --deals-end "$DEALS_TO_UTC"'),
    copyLabel: '复制时间换算命令',
  },
};

const route = ref<Route>('A');
const sourceByRoute = ref<Record<Route, Source>>({ A: 'dukascopy', B: 'mt5_throttled_python' });
const activeRoute = computed(() => routes[route.value === 'A' ? 0 : 1]);
const source = computed({
  get: () => sourceByRoute.value[route.value],
  set: (key: Source) => { sourceByRoute.value[route.value] = key; },
});
const current = computed(() => sources[source.value]);
const partition = computed(() => bash(
  'uv run --project alpharsix-research --frozen python alpharsix-research/tools/research_cli.py prepare-train-partition --route ' + current.value.inputRoute,
  '--raw-input "$RAW" --symbol XAUUSD --broker-symbol "$BROKER_SYMBOL"',
  '--venue "$SOURCE_VENUE" --source "$SOURCE_NAME" --instrument-type "$INSTRUMENT_TYPE"',
  '--license "$LICENSE_REFERENCE" --instruments "$SPEC" --clock ' + current.value.clock + ' --calendar "$CALENDAR"',
  '--train-start "$TRAIN_FROM" --holdout-start "$HOLDOUT_FROM" --holdout-end "$HOLDOUT_UNTIL"',
  '--train-out "$TRAIN_OUT" --holdout-out "$HOLDOUT_OUT"',
));

const feedback = ref<{ source: Source; text: string }>();
const copyMessage = computed(() => feedback.value?.source === source.value ? feedback.value.text : '');
async function copyCommand(text: string, label: string) {
  const forSource = source.value;
  try {
    await navigator.clipboard.writeText(text);
    feedback.value = { source: forSource, text: '已复制：' + label.replace(/^复制/, '') + '。请核对参数后在终端运行。' };
  } catch {
    feedback.value = { source: forSource, text: '无法访问剪贴板，请选中上方命令手动复制。' };
  }
}
</script>

<style scoped>
.route-guide {
  margin-top: 16px;
  padding: 16px;
  min-width: 0;
  border: 1px solid var(--el-border-color);
  border-radius: var(--el-border-radius-base);
  background: var(--el-fill-color-lighter);
}
.guide-header { display: flex; gap: 8px 20px; align-items: flex-start; justify-content: space-between; flex-wrap: wrap; }
.guide-header h3 { margin: 0; font-size: 16px; }
.guide-header p { margin: 5px 0 0; color: var(--el-text-color-regular); }
.guide-link { color: var(--el-color-primary); text-underline-offset: 3px; }
.route-fieldset { border: 0; padding: 0; margin: 14px 0; min-width: 0; }
.route-fieldset legend, .source-choice label { font-size: 13px; font-weight: 600; }
.route-options { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 8px; margin-top: 6px; }
.route-option {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 12px;
  border: 1px solid var(--el-border-color);
  border-radius: var(--el-border-radius-base);
  background: var(--el-bg-color);
  cursor: pointer;
}
.route-option:has(input:checked) { border-color: var(--el-color-primary); background: var(--el-color-primary-light-9); }
.route-option input { margin: 0; accent-color: var(--el-color-primary); }
.route-option small { display: block; margin-top: 3px; color: var(--el-text-color-regular); }
.source-choice { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.source-select { padding: 6px 9px; border: 1px solid var(--el-border-color); border-radius: 4px; color: var(--el-text-color-primary); background: var(--el-bg-color); }
.clock-pill { padding: 3px 7px; border-radius: 12px; background: var(--el-fill-color); font-size: 12px; }
.source-note { margin: 8px 0; color: var(--el-text-color-regular); }
.steps { padding-inline-start: 22px; margin: 12px 0 0; }
.steps > li + li { margin-top: 8px; }
.guide-step { min-width: 0; }
.guide-step summary { cursor: pointer; font-weight: 600; }
.guide-step p { margin: 8px 0; }
.guide-step pre { max-width: 100%; overflow: auto; padding: 8px 10px; background: var(--el-fill-color); border-radius: 4px; }
.copy-message { margin: 10px 0 0; }
@media (max-width: 520px) {
  .route-guide { padding: 12px; }
  .route-options { grid-template-columns: 1fr; }
}
</style>
