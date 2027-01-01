<template>
  <div class="page-section">
    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <div>
            <span class="card-hdr-title">引擎核心阈值与三层继承配置（config/alpharsix-engine-default.yaml）</span>
            <div style="font-size: 11.5px; color: var(--text-secondary); margin-top: 2px">
              global defaults → 4 类 InstrumentProfile → symbolOverrides · 当前 ConfigHash:
              <code class="mono" style="color: var(--apple-blue)">{{ configHash.slice(0, 16) }}</code>
            </div>
          </div>
          <div>
            <el-button size="small" @click="loadConfig">重新加载</el-button>
            <el-button
              v-if="activeTab !== 'yaml'"
              size="small"
              type="primary"
              :loading="saving"
              @click="saveForm"
            >
              保存表单配置
            </el-button>
          </div>
        </div>
      </template>

      <el-tabs v-if="cfg" v-model="activeTab">
        <el-tab-pane label="基础与风控" name="core">
          <el-form label-position="top" size="small" class="cfg-grid">
            <el-form-item label="经纪商时区模式">
              <el-select v-model="cfg.brokerTimeZoneMode" style="width: 100%">
                <el-option v-for="v in ['US_DST_EET', 'EU_DST_EET', 'UTC', 'FIXED_OFFSET', 'CUSTOM_ZONE_ID']" :key="v" :value="v" :label="v" />
              </el-select>
            </el-form-item>
            <el-form-item v-if="cfg.brokerTimeZoneMode === 'FIXED_OFFSET'" label="固定 UTC 偏移小时 (brokerFixedOffsetHours)">
              <el-input-number v-model="cfg.brokerFixedOffsetHours" :min="-12" :max="14" style="width: 100%" />
            </el-form-item>
            <el-form-item v-if="cfg.brokerTimeZoneMode === 'CUSTOM_ZONE_ID'" label="自定义 IANA 时区 (brokerCustomZoneId)">
              <el-input v-model="cfg.brokerCustomZoneId" placeholder="Europe/Helsinki" />
            </el-form-item>
            <el-form-item label="D1 日切模式">
              <el-select v-model="cfg.dailyRolloverMode" style="width: 100%">
                <el-option value="NY_CLOSE" label="NY_CLOSE (纽约收盘)" />
                <el-option value="UTC_MIDNIGHT" label="UTC_MIDNIGHT (UTC 00:00)" />
              </el-select>
            </el-form-item>
            <el-form-item label="休市断流重置阈值 (秒)"><el-input-number v-model="cfg.marketGapResetSec" style="width: 100%" /></el-form-item>
            <el-form-item label="休市重开保护时长 (秒)"><el-input-number v-model="cfg.reopenGuardSec" style="width: 100%" /></el-form-item>
            <el-form-item label="新闻黑窗前移 (秒)"><el-input-number v-model="cfg.newsBlackoutBeforeSec" style="width: 100%" /></el-form-item>
            <el-form-item label="新闻黑窗后延 (秒)"><el-input-number v-model="cfg.newsBlackoutAfterSec" style="width: 100%" /></el-form-item>
            <el-form-item label="样本内切分比例 (In-Sample)"><el-input-number v-model="cfg.inSampleRatio" :step="0.01" :precision="4" style="width: 100%" /></el-form-item>
          </el-form>
        </el-tab-pane>

        <el-tab-pane label="L1 M1 全局默认" name="micro">
          <el-form label-position="top" size="small" class="cfg-grid">
            <el-form-item label="H1 基线托底系数 α_floor"><el-input-number v-model="cfg.micro.h1AtrFloorAlpha" :step="0.05" :precision="2" style="width: 100%" /></el-form-item>
            <el-form-item label="最小驻留锁 (秒)"><el-input-number v-model="cfg.micro.minDwellSec" style="width: 100%" /></el-form-item>
            <el-form-item label="HALT 退出防抖 (秒)"><el-input-number v-model="cfg.micro.haltExitDebounceSec" style="width: 100%" /></el-form-item>
            <el-form-item label="点差倍率熔断上限"><el-input-number v-model="cfg.micro.spreadRatioHaltEnter" :step="0.1" :precision="2" style="width: 100%" /></el-form-item>
            <el-form-item label="TREND 切入 R_ATR"><el-input-number v-model="cfg.micro.trendEnterAtrRatio" :step="0.05" :precision="2" style="width: 100%" /></el-form-item>
            <el-form-item label="TREND 切入 ER_30s"><el-input-number v-model="cfg.micro.trendEnterEr30s" :step="0.02" :precision="2" style="width: 100%" /></el-form-item>
            <el-form-item label="TREND 极值回撤守卫 PB_30s"><el-input-number v-model="cfg.micro.trendEnterPullbackMax" :step="0.02" :precision="2" style="width: 100%" /></el-form-item>
            <el-form-item label="TREND 切入 BOCPD 概率"><el-input-number v-model="cfg.micro.trendEnterBocpdProb" :step="0.05" :precision="2" style="width: 100%" /></el-form-item>
            <el-form-item label="CHOP 切入 R_ATR"><el-input-number v-model="cfg.micro.chopEnterAtrRatio" :step="0.05" :precision="2" style="width: 100%" /></el-form-item>
            <el-form-item label="CHOP 切入 ER_30s 上限"><el-input-number v-model="cfg.micro.chopEnterEr30sMax" :step="0.02" :precision="2" style="width: 100%" /></el-form-item>
            <el-form-item label="CHOP 切入 2m 翻转率下限"><el-input-number v-model="cfg.micro.chopEnterFlipRateMin" :step="0.02" :precision="2" style="width: 100%" /></el-form-item>
            <el-form-item label="RANGE 切入 R_ATR 上限"><el-input-number v-model="cfg.micro.rangeEnterAtrRatioMax" :step="0.02" :precision="2" style="width: 100%" /></el-form-item>
          </el-form>
        </el-tab-pane>

        <el-tab-pane label="L2/L3 Bar 全局默认" name="bar">
          <el-form label-position="top" size="small" class="cfg-grid">
            <el-form-item label="冷启动预热 Bar 数"><el-input-number v-model="cfg.bar.warmupBars" style="width: 100%" /></el-form-item>
            <el-form-item label="最小驻留 Bar 数"><el-input-number v-model="cfg.bar.minDwellBars" style="width: 100%" /></el-form-item>
            <el-form-item label="高波爆发 R_ATR 切入"><el-input-number v-model="cfg.bar.trendEnterAtrRatio" :step="0.05" :precision="2" style="width: 100%" /></el-form-item>
            <el-form-item label="高波爆发 ER_10 切入"><el-input-number v-model="cfg.bar.trendEnterEr10" :step="0.02" :precision="2" style="width: 100%" /></el-form-item>
            <el-form-item label="推土机单边 R_ATR 切入"><el-input-number v-model="cfg.bar.bulldozerEnterAtrRatio" :step="0.05" :precision="2" style="width: 100%" /></el-form-item>
            <el-form-item label="推土机单边 ER_10 切入"><el-input-number v-model="cfg.bar.bulldozerEnterEr10" :step="0.02" :precision="2" style="width: 100%" /></el-form-item>
            <el-form-item label="趋势强确认 ADX(14)"><el-input-number v-model="cfg.bar.trendConfirmAdxStrong" :step="1" style="width: 100%" /></el-form-item>
            <el-form-item label="低滞后加速确认 ADX"><el-input-number v-model="cfg.bar.trendConfirmAdxAccel" :step="1" style="width: 100%" /></el-form-item>
            <el-form-item label="CHOP 切入 CHOP(14) 下限"><el-input-number v-model="cfg.bar.chopEnterChopMin" :step="1" style="width: 100%" /></el-form-item>
            <el-form-item label="CHOP 切入影线比 W_3 下限"><el-input-number v-model="cfg.bar.chopEnterWickRatioMin" :step="0.02" :precision="2" style="width: 100%" /></el-form-item>
            <el-form-item label="RANGE 切入 R_ATR 上限"><el-input-number v-model="cfg.bar.rangeEnterAtrRatioMax" :step="0.02" :precision="2" style="width: 100%" /></el-form-item>
            <el-form-item label="RANGE 切入 ADX 上限"><el-input-number v-model="cfg.bar.rangeEnterAdxMax" :step="1" style="width: 100%" /></el-form-item>
          </el-form>
        </el-tab-pane>

        <el-tab-pane label="四类品种画像 (Profiles)" name="profiles">
          <div class="profile-grid">
            <div v-for="prof in PROFILE_KEYS" :key="prof" class="profile-card">
              <div class="profile-title">{{ prof }}</div>
              <el-form label-position="top" size="small" class="cfg-grid-2">
                <el-form-item label="α_floor"><el-input-number v-model="cfg.profiles[prof].h1AtrFloorAlpha" :step="0.05" :precision="2" placeholder="继承全局" style="width: 100%" /></el-form-item>
                <el-form-item label="PB_30s 上限"><el-input-number v-model="cfg.profiles[prof].trendEnterPullbackMax" :step="0.02" :precision="2" placeholder="继承全局" style="width: 100%" /></el-form-item>
                <el-form-item label="HALT防抖(s)"><el-input-number v-model="cfg.profiles[prof].haltExitDebounceSec" placeholder="继承全局" style="width: 100%" /></el-form-item>
                <el-form-item label="M1 Trend R_ATR"><el-input-number v-model="cfg.profiles[prof].microTrendEnterAtrRatio" :step="0.05" :precision="2" placeholder="继承全局" style="width: 100%" /></el-form-item>
                <el-form-item label="Bar Trend R_ATR"><el-input-number v-model="cfg.profiles[prof].barTrendEnterAtrRatio" :step="0.05" :precision="2" placeholder="继承全局" style="width: 100%" /></el-form-item>
                <el-form-item label="Bar Bulldozer R_ATR"><el-input-number v-model="cfg.profiles[prof].barBulldozerEnterAtrRatio" :step="0.05" :precision="2" placeholder="继承全局" style="width: 100%" /></el-form-item>
                <el-form-item label="Bar CHOP Wick W_3"><el-input-number v-model="cfg.profiles[prof].barChopEnterWickRatioMin" :step="0.02" :precision="2" placeholder="继承全局" style="width: 100%" /></el-form-item>
                <el-form-item label="Bar CHOP(14) 下限"><el-input-number v-model="cfg.profiles[prof].barChopEnterChopMin" :step="1" placeholder="继承全局" style="width: 100%" /></el-form-item>
              </el-form>
            </div>
          </div>
        </el-tab-pane>

        <el-tab-pane label="单品种覆写 (symbolOverrides)" name="overrides">
          <div style="display: flex; gap: 8px; margin-bottom: 12px">
            <el-select v-model="newOverrideSymbol" size="small" placeholder="选择品种添加覆写" style="width: 160px">
              <el-option v-for="i in store.instruments" :key="i.symbol" :label="i.symbol" :value="i.symbol" />
            </el-select>
            <el-button size="small" type="primary" @click="addSymbolOverride">+ 添加单品种覆写</el-button>
            <span style="font-size: 11.5px; color: var(--text-tertiary); align-self: center">防过拟合纪律：仅在 OOS 盲测验证有效时微调 1~2 个旋钮</span>
          </div>
          <el-empty v-if="Object.keys(cfg.symbolOverrides || {}).length === 0" description="当前为空（零覆写基线状态）" />
          <div v-else class="profile-grid">
            <div v-for="sym in Object.keys(cfg.symbolOverrides)" :key="sym" class="profile-card">
              <div class="card-hdr" style="margin-bottom: 8px">
                <b style="color: var(--apple-blue)">{{ sym }}</b>
                <el-button link type="danger" size="small" @click="removeSymbolOverride(sym)">移除覆写</el-button>
              </div>
              <el-form label-position="top" size="small" class="cfg-grid-2">
                <el-form-item label="α_floor"><el-input-number v-model="cfg.symbolOverrides[sym].h1AtrFloorAlpha" :step="0.05" :precision="2" placeholder="继承画像" style="width: 100%" /></el-form-item>
                <el-form-item label="M1 Trend R_ATR"><el-input-number v-model="cfg.symbolOverrides[sym].microTrendEnterAtrRatio" :step="0.05" :precision="2" placeholder="继承画像" style="width: 100%" /></el-form-item>
                <el-form-item label="Bar Trend R_ATR"><el-input-number v-model="cfg.symbolOverrides[sym].barTrendEnterAtrRatio" :step="0.05" :precision="2" placeholder="继承画像" style="width: 100%" /></el-form-item>
                <el-form-item label="Bar CHOP Wick W_3"><el-input-number v-model="cfg.symbolOverrides[sym].barChopEnterWickRatioMin" :step="0.02" :precision="2" placeholder="继承画像" style="width: 100%" /></el-form-item>
              </el-form>
            </div>
          </div>
        </el-tab-pane>

        <el-tab-pane label="完整 YAML 源码" name="yaml">
          <el-input v-model="rawYaml" type="textarea" :rows="22" class="mono" />
          <div style="margin-top: 10px; text-align: right">
            <el-button type="primary" :loading="saving" @click="saveYaml">校验并保存 YAML 源码</el-button>
          </div>
        </el-tab-pane>
      </el-tabs>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { ref, onMounted } from 'vue';
import { ElMessage } from 'element-plus';
import { apiRequest } from '@/api/client';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { getErrorMessage } from '@/utils/diagnostics';

interface EngineProfileOverride {
  h1AtrFloorAlpha?: number;
  trendEnterPullbackMax?: number;
  haltExitDebounceSec?: number;
  microTrendEnterAtrRatio?: number;
  barTrendEnterAtrRatio?: number;
  barBulldozerEnterAtrRatio?: number;
  barChopEnterWickRatioMin?: number;
  barChopEnterChopMin?: number;
  [key: string]: unknown;
}

interface EngineConfigData {
  brokerTimeZoneMode: string;
  brokerFixedOffsetHours?: number;
  brokerCustomZoneId?: string;
  dailyRolloverMode: string;
  marketGapResetSec: number;
  reopenGuardSec: number;
  newsBlackoutBeforeSec: number;
  newsBlackoutAfterSec: number;
  inSampleRatio: number;
  micro: {
    h1AtrFloorAlpha: number;
    minDwellSec: number;
    haltExitDebounceSec: number;
    spreadRatioHaltEnter: number;
    trendEnterAtrRatio: number;
    trendEnterEr30s: number;
    trendEnterPullbackMax: number;
    trendEnterBocpdProb: number;
    chopEnterAtrRatio: number;
    chopEnterEr30sMax: number;
    chopEnterFlipRateMin: number;
    rangeEnterAtrRatioMax: number;
    [key: string]: unknown;
  };
  bar: {
    warmupBars: number;
    minDwellBars: number;
    trendEnterAtrRatio: number;
    trendEnterEr10: number;
    bulldozerEnterAtrRatio: number;
    bulldozerEnterEr10: number;
    trendConfirmAdxStrong: number;
    trendConfirmAdxAccel: number;
    chopEnterChopMin: number;
    chopEnterWickRatioMin: number;
    rangeEnterAtrRatioMax: number;
    rangeEnterAdxMax: number;
    [key: string]: unknown;
  };
  profiles: Record<string, EngineProfileOverride>;
  symbolOverrides: Record<string, EngineProfileOverride>;
  [key: string]: unknown;
}

const store = useAlpharsixStore();
const PROFILE_KEYS = ['HIGH_BETA_METAL', 'HIGH_BETA_CROSS', 'LIQUID_MAJOR', 'MEAN_REVERTING_CROSS'];

const activeTab = ref('core');
const cfg = ref<EngineConfigData | null>(null);
const rawYaml = ref('');
const configHash = ref('--');
const saving = ref(false);
const newOverrideSymbol = ref('');

async function loadConfig() {
  try {
    const res = await apiRequest<{ config: EngineConfigData; rawYaml: string; configHash: string }>('/config/engine');
    const c = res.config;
    c.profiles = c.profiles || {};
    PROFILE_KEYS.forEach((k) => {
      if (!c.profiles[k]) c.profiles[k] = {};
    });
    c.symbolOverrides = c.symbolOverrides || {};
    cfg.value = c;
    rawYaml.value = res.rawYaml;
    configHash.value = res.configHash;
  } catch (e: unknown) {
    ElMessage.error(`加载引擎配置失败: ${getErrorMessage(e)}`);
  }
}

function addSymbolOverride() {
  if (!newOverrideSymbol.value || !cfg.value) return;
  if (!cfg.value.symbolOverrides[newOverrideSymbol.value]) {
    cfg.value.symbolOverrides[newOverrideSymbol.value] = {};
  }
}

function removeSymbolOverride(sym: string) {
  if (cfg.value?.symbolOverrides) {
    delete cfg.value.symbolOverrides[sym];
  }
}

async function saveForm() {
  saving.value = true;
  try {
    const res = await apiRequest<{ configHash: string }>('/config/engine', 'PUT', { config: cfg.value });
    configHash.value = res.configHash;
    ElMessage.success(`三层配置已保存 (ConfigHash: ${res.configHash.slice(0, 12)})`);
    await loadConfig();
  } catch (e: unknown) {
    ElMessage.error(`保存失败: ${getErrorMessage(e)}`);
  } finally {
    saving.value = false;
  }
}

async function saveYaml() {
  saving.value = true;
  try {
    const res = await apiRequest<{ configHash: string }>('/config/engine', 'PUT', { rawYaml: rawYaml.value });
    configHash.value = res.configHash;
    ElMessage.success(`YAML 校验通过并已保存 (ConfigHash: ${res.configHash.slice(0, 12)})`);
    await loadConfig();
  } catch (e: unknown) {
    ElMessage.error(`YAML 校验或保存失败: ${getErrorMessage(e)}`);
  } finally {
    saving.value = false;
  }
}

onMounted(loadConfig);
</script>

<style scoped>
.cfg-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(220px, 1fr)); gap: 12px; }
.cfg-grid-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 8px; }
.profile-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(360px, 1fr)); gap: 12px; }
.profile-card {
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-radius: 12px;
  padding: 13px 14px;
}
.profile-title { font-weight: 600; color: var(--apple-blue); margin-bottom: 10px; font-size: 13px; }
</style>
