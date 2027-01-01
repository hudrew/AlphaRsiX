<template>
  <div class="status-cluster">
    <el-popover placement="bottom-end" :width="356" trigger="click">
      <template #reference>
        <button
          class="stream-pill"
          :class="`ds-${activeDsStatus}`"
          title="点击切换 K 线数据源、自动刷新频率或排查健康"
        >
          <span class="live-dot" :class="{ pulsing: store.livePollSec > 0 }" />
          <span class="stream-state">{{ store.livePollSec > 0 ? 'LIVE' : '静态' }}</span>
          <span class="stream-sep" />
          <span class="ds-name">{{ activeDsShortName }}</span>
          <span v-if="store.livePollSec > 0" class="stream-rate mono">{{ store.livePollSec }}s</span>
        </button>
      </template>

      <div class="ds-pop">
        <div class="ds-pop-hdr">
          <div>
            <div class="ds-pop-title">实时行情流与数据源</div>
            <div class="ds-pop-sub">
              当前: <b>{{ activeDsName }}</b>
              <span v-if="activeDsLatency != null" class="mono"> · {{ activeDsLatency }}ms</span>
            </div>
          </div>
          <el-button
            link
            type="primary"
            size="small"
            @click="router.push({ path: '/external-sources', query: { tab: 'kline' } })"
          >
            管理中心 →
          </el-button>
        </div>

        <div class="ds-pop-section">
          <div class="ds-pop-lbl">自动轮询刷新</div>
          <el-radio-group
            :model-value="store.livePollSec"
            size="small"
            @change="(v: string | number | boolean | undefined) => store.setLivePollSec(Number(v))"
          >
            <el-radio-button :value="15">15s</el-radio-button>
            <el-radio-button :value="30">30s</el-radio-button>
            <el-radio-button :value="60">60s</el-radio-button>
            <el-radio-button :value="0">暂停</el-radio-button>
          </el-radio-group>
        </div>

        <div class="ds-pop-toggle">
          <span>异常自动故障切换</span>
          <el-switch
            :model-value="autoSwitchOn"
            size="small"
            @change="(v: string | number | boolean) => store.toggleAutoSwitch(Boolean(v))"
          />
        </div>

        <div class="ds-pop-list">
          <div
            v-for="src in enabledDataSources"
            :key="src.id"
            class="ds-pop-row"
            :class="{ active: src.active }"
          >
            <div class="ds-pop-row-left">
              <span class="ds-dot" :class="`dot-${src.health?.status || 'UNKNOWN'}`" />
              <div>
                <div class="ds-pop-row-name">
                  {{ src.name }}
                  <el-tag v-if="src.active" size="small" type="success" style="margin-left: 4px">活跃</el-tag>
                </div>
                <div class="ds-pop-row-meta mono">
                  P{{ src.priority }} · {{ src.type }}
                  <span v-if="src.health?.latencyMs != null"> · {{ src.health.latencyMs }}ms</span>
                </div>
              </div>
            </div>
            <el-button
              v-if="!src.active"
              size="small"
              type="primary"
              plain
              :loading="store.switchingDataSource"
              @click="store.switchDataSource(src.id, true)"
            >
              切换
            </el-button>
          </div>
        </div>

        <div class="ds-pop-foot">
          <el-button
            size="small"
            :loading="store.checkingDataSources"
            @click="store.runDataSourcesHealthCheck(false)"
          >
            仅检查健康
          </el-button>
          <el-button
            size="small"
            type="primary"
            :loading="store.syncingLive"
            @click="store.syncFreeApiNow()"
          >
            立即拉取 K 线
          </el-button>
        </div>
      </div>
    </el-popover>

    <el-tooltip content="立即同步实时行情" placement="bottom">
      <button
        class="icon-btn sync-btn"
        :class="{ spinning: store.syncingLive }"
        :disabled="store.syncingLive"
        @click="store.syncFreeApiNow()"
      >
        <el-icon><Refresh /></el-icon>
      </button>
    </el-tooltip>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue';
import { useRouter } from 'vue-router';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import type { DataSourceItem } from '@/types/alpharsix';

const router = useRouter();
const store = useAlpharsixStore();

const activeDs = computed(() => store.dataSourcesState?.activeSource || store.sysStatus?.activeKlineSource || null);
const activeDsName = computed(() => activeDs.value?.name || 'Yahoo Finance 主节点');
const activeDsShortName = computed(() => {
  const n = activeDsName.value;
  return n.length > 13 ? n.slice(0, 13) + '…' : n;
});
const activeDsStatus = computed(() => String(activeDs.value?.status || 'UNKNOWN').toLowerCase());
const activeDsLatency = computed(() => activeDs.value?.latencyMs ?? null);
const autoSwitchOn = computed(() =>
  store.dataSourcesState
    ? Boolean(store.dataSourcesState.autoSwitchEnabled)
    : Boolean(store.sysStatus?.activeKlineSource?.autoSwitchEnabled ?? true)
);
const enabledDataSources = computed<DataSourceItem[]>(() =>
  (store.dataSourcesState?.sources || []).filter((s) => s.enabled)
);
</script>

<style scoped>
.status-cluster { display: inline-flex; align-items: center; gap: 6px; }
.stream-pill {
  height: 30px;
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 0 11px;
  border-radius: 999px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  color: var(--text-primary);
  font-size: 12px;
  cursor: pointer;
  transition: background-color 0.15s ease, border-color 0.15s ease;
}
.stream-pill:hover { background: var(--bg-hover); border-color: var(--border-strong); }
.stream-pill.ds-healthy { border-color: var(--tint-green-border); }
.stream-pill.ds-degraded { border-color: var(--tint-orange-border); }
.stream-pill.ds-unhealthy { border-color: var(--tint-red-border); }

.live-dot { width: 7px; height: 7px; border-radius: 50%; background: var(--text-tertiary); flex-shrink: 0; }
.live-dot.pulsing {
  background: var(--apple-green);
  box-shadow: 0 0 8px var(--tint-green-border);
  animation: livePulse 1.8s ease-in-out infinite;
}
@keyframes livePulse { 0%, 100% { opacity: 1; transform: scale(1); } 50% { opacity: 0.4; transform: scale(0.84); } }
.stream-state { font-size: 11px; font-weight: 700; letter-spacing: 0.03em; color: var(--apple-green); }
.stream-sep { width: 1px; height: 12px; background: var(--border-color); }
.ds-name { font-weight: 500; max-width: 118px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: var(--text-primary); }
.stream-rate { font-size: 10.5px; color: var(--text-tertiary); }

.icon-btn {
  position: relative;
  width: 30px;
  height: 30px;
  border-radius: 8px;
  border: 1px solid var(--border-hairline);
  background: var(--bg-subtle);
  color: var(--text-secondary);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  font-size: 15px;
  transition: background-color 0.15s ease, color 0.15s ease, border-color 0.15s ease, transform 0.1s ease;
}
.icon-btn:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
  border-color: var(--border-strong);
}
.icon-btn:active { transform: scale(0.95); }
.sync-btn.spinning .el-icon { animation: spin360 0.9s linear infinite; }
@keyframes spin360 { from { transform: rotate(0deg); } to { transform: rotate(360deg); } }

.ds-pop { display: flex; flex-direction: column; gap: 11px; }
.ds-pop-hdr {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  border-bottom: 1px solid var(--border-hairline);
  padding-bottom: 9px;
}
.ds-pop-title { font-weight: 600; font-size: 13.5px; color: var(--text-primary); }
.ds-pop-sub { font-size: 11.5px; color: var(--text-secondary); margin-top: 2px; }
.ds-pop-section { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
.ds-pop-lbl { font-size: 12px; color: var(--text-secondary); font-weight: 500; }
.ds-pop-toggle {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 8px 10px;
  border-radius: 10px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  font-size: 12px;
  color: var(--text-primary);
}
.ds-pop-list { display: flex; flex-direction: column; gap: 6px; max-height: 220px; overflow-y: auto; }
.ds-pop-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  padding: 8px 10px;
  border-radius: 10px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
}
.ds-pop-row.active { border-color: var(--tint-green-border); background: var(--tint-green); }
.ds-pop-row-left { display: flex; align-items: center; gap: 8px; min-width: 0; }
.ds-dot { width: 7px; height: 7px; border-radius: 50%; flex-shrink: 0; background: var(--text-tertiary); }
.dot-HEALTHY { background: var(--apple-green); box-shadow: 0 0 6px var(--tint-green-border); }
.dot-DEGRADED { background: var(--apple-orange); }
.dot-UNHEALTHY { background: var(--apple-red); box-shadow: 0 0 6px var(--tint-red-border); }
.dot-DISABLED { background: var(--text-tertiary); }
.ds-pop-row-name { font-size: 12.5px; font-weight: 600; color: var(--text-primary); }
.ds-pop-row-meta { font-size: 10.5px; color: var(--text-secondary); }
.ds-pop-foot {
  display: flex;
  justify-content: space-between;
  gap: 8px;
  padding-top: 8px;
  border-top: 1px solid var(--border-hairline);
}
</style>
