<template>
  <!-- DIALOG: MANUAL UPLOAD ARCHIVE -->
  <el-dialog
    :model-value="importDialogVisible"
    title="手动上传 MT5 回测报告建档"
    width="640px"
    @update:model-value="(v: boolean) => $emit('update:importDialogVisible', v)"
  >
    <el-form :model="importForm" label-position="top" size="small">
      <div class="form-grid-2">
        <el-form-item label="存档名称（留空自动提取）">
          <el-input v-model="importForm.name" placeholder="例如：XAU 趋势策略 v2.1 全年实盘报价回测" />
        </el-form-item>
        <el-form-item label="版本标签 (可选)">
          <el-input v-model="importForm.versionTag" placeholder="如 v2.1-sl320" />
        </el-form-item>
      </div>

      <div class="form-grid-3">
        <el-form-item label="EA 名称（可自动解析）">
          <el-input v-model="importForm.eaName" placeholder="如 GoldBreakoutEA" />
        </el-form-item>
        <el-form-item label="品种（可自动解析）">
          <el-input v-model="importForm.symbol" placeholder="XAUUSD" />
        </el-form-item>
        <el-form-item label="周期（可自动解析）">
          <el-input v-model="importForm.timeframe" placeholder="H1" />
        </el-form-item>
      </div>

      <el-form-item label="1. 选择 MT5 回测报告文件（支持 MT5 HTML 中英文 / XML 优化报告 / MQL5 JSON）*">
        <input type="file" accept=".htm,.html,.xml,.json" @change="(ev) => $emit('import-report-file', ev)" />
        <div v-if="importForm.reportFilename" class="mono muted" style="margin-top: 4px">
          已读取: {{ importForm.reportFilename }}
        </div>
      </el-form-item>

      <el-form-item label="2. 附带 .set 参数文件（可选，方便 AI 给出精准参数修改建议）">
        <input type="file" accept=".set,.txt" @change="(ev) => $emit('import-set-file', ev)" />
        <div v-if="importForm.setFilename" class="mono muted" style="margin-top: 4px">已读取: {{ importForm.setFilename }}</div>
      </el-form-item>

      <el-form-item label="3. 附带 EA 核心 MQL5 逻辑片段（可选，帮助 AI 给出代码级优化建议）">
        <el-input v-model="importForm.eaSourceSnippet" type="textarea" :rows="4" placeholder="可粘贴 OnTick() 入场/止损/移盈核心代码片段..." class="mono" />
      </el-form-item>

      <div class="form-grid-2">
        <el-form-item label="备注说明">
          <el-input v-model="importForm.notes" placeholder="记录本次测试目的、数据源质量等" />
        </el-form-item>
        <el-form-item label="星标保护">
          <el-checkbox v-model="importForm.starred">建档后立即星标锁定（防误删）</el-checkbox>
        </el-form-item>
      </div>
    </el-form>

    <template #footer>
      <el-button @click="$emit('update:importDialogVisible', false)">取消</el-button>
      <el-button type="primary" :loading="importing" @click="$emit('submit-import')">解析并手动存档</el-button>
    </template>
  </el-dialog>

  <!-- DIALOG: EDIT ARCHIVE METADATA -->
  <el-dialog
    :model-value="editDialogVisible"
    title="编辑存档信息与 MQL5 代码片段"
    width="580px"
    @update:model-value="(v: boolean) => $emit('update:editDialogVisible', v)"
  >
    <el-form :model="editForm" label-position="top" size="small">
      <el-form-item label="存档名称"><el-input v-model="editForm.name" /></el-form-item>
      <div class="form-grid-2">
        <el-form-item label="版本标签"><el-input v-model="editForm.versionTag" /></el-form-item>
        <el-form-item label="标签（逗号分隔）"><el-input v-model="editForm.tagsStr" /></el-form-item>
      </div>
      <el-form-item label="备注"><el-input v-model="editForm.notes" type="textarea" :rows="2" /></el-form-item>
      <el-form-item label="附带 MQL5 代码片段（供 AI 诊断读取）">
        <el-input v-model="editForm.eaSourceSnippet" type="textarea" :rows="5" class="mono" />
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="$emit('update:editDialogVisible', false)">取消</el-button>
      <el-button type="primary" :loading="savingEdit" @click="$emit('save-edit')">保存</el-button>
    </template>
  </el-dialog>

  <!-- DRAWER: WINDOWS AGENT & MQL5 GUIDE -->
  <el-drawer
    :model-value="agentGuideVisible"
    title="Windows 本机 MT5 Agent & 自动存档接入指南"
    size="540px"
    @update:model-value="(v: boolean) => $emit('update:agentGuideVisible', v)"
  >
    <div class="guide-body">
      <h4>1. 启动本机 Python 3 Agent（零第三方依赖）</h4>
      <p class="muted">在 Windows PowerShell 中运行以下命令，即可自动发现本机 MT5、执行网页端下发的回测/优化任务，并实时监听报告目录自动存档：</p>
      <pre class="code-box mono">{{ agentStartCommand }}</pre>

      <h4>2. MT5 GUI 手动回测也能自动存档（两种零摩擦方式）</h4>
      <ul class="guide-ul">
        <li><b>方式 A（目录监听）</b>：在 MT5 策略测试器跑完回测后，右键报告 → 保存为报告，存入 <code>~/Documents/MT5-Backtest-AutoArchive/</code>，Agent 2 秒内自动捕获并去重存档。</li>
        <li><b>方式 B（MQL5 2 行钩子，连保存报告都省去）</b>：复制 <code>scripts/mql5/AlpharsixBacktestExporter.mqh</code> 到 <code>MQL5/Include/</code>，在你的 EA 中添加：</li>
      </ul>
      <pre class="code-box mono">#include &lt;AlpharsixBacktestExporter.mqh&gt;

void OnTesterDeinit()
{
   AlpharsixExportBacktestResult("MyStrategyEA");
}</pre>

      <h4>3. 当前已连接 Agent 详情</h4>
      <el-empty v-if="!agents.length" description="暂未检测到在线的 Windows Agent" :image-size="60" />
      <div v-for="ag in agents" :key="ag.agentId" class="agent-card mono">
        <div><b>{{ ag.agentId }}</b> ({{ ag.hostName }}) · <el-tag size="small" :type="ag.online ? 'success' : 'info'">{{ ag.online ? 'ONLINE' : 'OFFLINE' }}</el-tag></div>
        <div class="muted">MT5: {{ ag.mt5TerminalPath || '--' }}</div>
        <div class="muted">发现 .ex5: {{ ag.expertCount }} 个 · .set: {{ ag.presetCount }} 个</div>
        <div class="muted">监听目录: {{ (ag.watchDirs || []).join(' ; ') }}</div>
      </div>
    </div>
  </el-drawer>
</template>

<script setup lang="ts">
import type { Mt5BacktestEditForm, Mt5BacktestImportForm } from '@/composables/useMt5BacktestArchives';

export interface Mt5AgentInfo {
  agentId: string;
  hostName?: string;
  online?: boolean;
  mt5TerminalPath?: string;
  expertCount?: number;
  presetCount?: number;
  watchDirs?: string[];
}

defineProps<{
  importDialogVisible: boolean;
  importing: boolean;
  importForm: Mt5BacktestImportForm;
  editDialogVisible: boolean;
  savingEdit: boolean;
  editForm: Mt5BacktestEditForm;
  agentGuideVisible: boolean;
  agentStartCommand: string;
  agents: Mt5AgentInfo[];
}>();

defineEmits<{
  'update:importDialogVisible': [v: boolean];
  'update:editDialogVisible': [v: boolean];
  'update:agentGuideVisible': [v: boolean];
  'import-report-file': [ev: Event];
  'import-set-file': [ev: Event];
  'submit-import': [];
  'save-edit': [];
}>();
</script>

<style scoped>
.form-grid-2 { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; }
.form-grid-3 { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 12px; }
.guide-body { display: flex; flex-direction: column; gap: 10px; font-size: 13px; }
.code-box { margin: 0; padding: 10px 12px; border-radius: 8px; background: var(--bg-code); border: 1px solid var(--border-hairline); font-size: 11.5px; overflow-x: auto; white-space: pre-wrap; }
.agent-card { padding: 8px 10px; border-radius: 8px; background: var(--bg-subtle); border: 1px solid var(--border-hairline); font-size: 11.5px; display: flex; flex-direction: column; gap: 3px; }
.muted { font-size: 11.5px; color: var(--text-secondary); }
.mono { font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace; font-variant-numeric: tabular-nums; }
</style>
