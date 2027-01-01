<template>
  <el-card shadow="never">
    <template #header>
      <div class="card-hdr">
        <span class="card-hdr-title">AI 认知研判审计明细表 (Spring AI Alibaba Graph + LangChain4j)</span>
        <div style="display: flex; gap: 8px">
          <el-select :model-value="symFilter" size="small" style="width: 120px" @update:model-value="(v: string) => $emit('update:symFilter', v)">
            <el-option label="全部品种" value="ALL" />
            <el-option v-for="s in activeSymbols" :key="s" :label="s" :value="s" />
          </el-select>
          <el-select :model-value="vetoFilter" size="small" style="width: 130px" @update:model-value="(v: string) => $emit('update:vetoFilter', v)">
            <el-option label="全部裁决" value="ALL" />
            <el-option label="仅灰区否决" value="VETO" />
            <el-option label="仅认同量化" value="AGREE" />
          </el-select>
        </div>
      </div>
    </template>

    <el-table :data="auditRows.slice(0, 100)" stripe size="small" max-height="420">
      <el-table-column label="UTC 时间" width="165">
        <template #default="{ row }"><code class="mono">{{ formatUtc(row.utcTimestampMs) }}</code></template>
      </el-table-column>
      <el-table-column label="品种 / 周期" width="125">
        <template #default="{ row }"><b>{{ row.symbol }}</b> · {{ tfLabel(row.timeframe) }}</template>
      </el-table-column>
      <el-table-column label="AI 判定" width="195">
        <template #default="{ row }">{{ row.aiAlpharsix }} ({{ DIR_ICON[row.aiDirection] || '—' }} {{ Math.round(row.aiConfidence * 100) }}%)</template>
      </el-table-column>
      <el-table-column label="裁决" width="95">
        <template #default="{ row }">
          <el-tag :type="row.vetoRecommended ? 'warning' : 'success'" size="small" effect="dark">
            {{ row.vetoRecommended ? '灰区否决' : '认同量化' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="形态标签" min-width="190">
        <template #default="{ row }">
          <span v-for="p in row.keyPatterns" :key="p" class="pattern-pill">{{ p }}</span>
        </template>
      </el-table-column>
      <el-table-column prop="reasoningSummary" label="中文研判理由" min-width="250" />
      <el-table-column label="模型 / 耗时" width="185">
        <template #default="{ row }">
          <div class="mono" style="font-size: 11.5px; color: var(--text-primary)">{{ row.model || '--' }}</div>
          <div class="cell-sub mono">{{ row.provider }} · {{ row.fromCache ? 'CACHE' : `${row.latencyMs}ms` }}</div>
        </template>
      </el-table-column>
    </el-table>
  </el-card>

  <el-card shadow="never">
    <template #header>
      <div class="card-hdr" style="flex-wrap: wrap; gap: 8px">
        <div style="display: flex; align-items: center; gap: 8px">
          <span class="card-hdr-title">AI 灰区否决归因审计 &amp; In-Sample 实证 RAG 原型库（F5 · 零 OOS 泄露）</span>
          <el-tag size="small" type="success" effect="plain">
            IS 实证原型 {{ ragState.empiricalCount }} / 总计 {{ ragState.totalCount }}
          </el-tag>
        </div>
        <div style="display: flex; gap: 8px; flex-wrap: wrap">
          <el-button size="small" type="primary" plain :loading="rebuildingRag" @click="$emit('rebuild-rag')">从本地 IS 数据重建 RAG</el-button>
          <el-button size="small" @click="$emit('refresh-analytics')">刷新归因与 RAG</el-button>
        </div>
      </div>
    </template>

    <div v-if="aiAttribution" class="ai-kpi-strip" style="margin-bottom: 12px">
      <div class="kpi-tile">
        <div class="kpi-lbl">AI 灰区否决归因 (True / False Veto)</div>
        <div class="kpi-val-row">
          <b class="mono" style="color: var(--apple-green)">{{ aiAttribution.trueVetoCount }} 救险</b>
          <span class="kpi-sub">/</span>
          <b class="mono" style="color: var(--apple-red)">{{ aiAttribution.falseVetoCount }} 误杀</b>
        </div>
        <div class="kpi-sub">否决精准率: {{ (aiAttribution.vetoPrecision * 100).toFixed(1) }}% (总否决 {{ aiAttribution.vetoCount }})</div>
      </div>
      <div class="kpi-tile">
        <div class="kpi-lbl">认同量化准确率</div>
        <div class="kpi-val-row">
          <b class="mono" style="color: var(--apple-blue)">{{ (aiAttribution.agreeAccuracy * 100).toFixed(1) }}%</b>
        </div>
        <div class="kpi-sub">总评估 {{ aiAttribution.evaluatedAssessments }} / {{ aiAttribution.totalAssessments }} 次</div>
      </div>
      <div class="kpi-tile">
        <div class="kpi-lbl">缓存命中率 &amp; 延迟</div>
        <div class="kpi-val-row">
          <b class="mono">{{ (aiAttribution.cacheHitRate * 100).toFixed(1) }}%</b>
          <span class="kpi-sub">均 {{ aiAttribution.avgLatencyMs }}ms · P95 {{ aiAttribution.p95LatencyMs }}ms</span>
        </div>
        <div class="kpi-sub">估算远程 Token 消耗: {{ Number(aiAttribution.estimatedTokensUsed || 0).toLocaleString() }}</div>
      </div>
    </div>

    <el-table :data="ragState.archetypes || []" stripe size="small" max-height="300" empty-text="暂无 RAG 原型">
      <el-table-column prop="id" label="原型 ID" width="200">
        <template #default="{ row }"><code class="mono">{{ row.id }}</code></template>
      </el-table-column>
      <el-table-column label="来源" width="115">
        <template #default="{ row }">
          <el-tag size="small" :type="row.source === 'EMPIRICAL_IS' ? 'success' : 'info'" effect="dark">
            {{ row.source === 'EMPIRICAL_IS' ? 'IS 实证学习' : '结构先验' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="labelCn" label="形态描述" min-width="210" />
      <el-table-column prop="dominantOutcome" label="主导形态" width="145" />
      <el-table-column label="延续 / 回归胜率" width="140" align="right">
        <template #default="{ row }">
          <span class="mono">{{ (row.continuationWinRate * 100).toFixed(0) }}% / {{ (row.reversionWinRate * 100).toFixed(0) }}%</span>
        </template>
      </el-table-column>
      <el-table-column label="IS 样本数" width="85" align="center">
        <template #default="{ row }"><span class="mono">{{ row.sampleCount || '—' }}</span></template>
      </el-table-column>
    </el-table>
  </el-card>
</template>

<script setup lang="ts">
import { DIR_ICON, formatUtc, tfLabel } from '@/api/client';
import type { AiAttributionStats, AiAuditRow, RagState } from './types';

defineProps<{
  auditRows: AiAuditRow[];
  activeSymbols: string[];
  symFilter: string;
  vetoFilter: string;
  aiAttribution: AiAttributionStats | null;
  ragState: RagState;
  rebuildingRag: boolean;
}>();

defineEmits<{
  'update:symFilter': [v: string];
  'update:vetoFilter': [v: string];
  'rebuild-rag': [];
  'refresh-analytics': [];
}>();
</script>

<style scoped>
.ai-kpi-strip { display: grid; grid-template-columns: repeat(auto-fit, minmax(220px, 1fr)); gap: 12px; }
.kpi-tile { background: var(--bg-card); border: 1px solid var(--border-hairline); border-radius: var(--radius-card); box-shadow: var(--shadow-card); padding: 14px 16px; display: flex; flex-direction: column; gap: 5px; }
.kpi-lbl { font-size: 11.5px; color: var(--text-secondary); font-weight: 500; }
.kpi-val-row { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; font-size: 14px; color: var(--text-primary); }
.kpi-sub { font-size: 11px; color: var(--text-tertiary); }
.cell-sub { font-size: 11px; color: var(--text-tertiary); margin-top: 2px; }
.pattern-pill { display: inline-block; margin: 2px; padding: 2px 7px; border-radius: 6px; font-size: 11px; font-weight: 600; background: var(--tint-purple); color: var(--apple-purple); border: 1px solid var(--tint-purple-border); }
</style>
