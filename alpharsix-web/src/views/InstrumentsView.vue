<template>
  <div class="page-section">
    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
            <span class="card-hdr-title">品种规格元数据管理（config/instruments.yaml）</span>
            <el-tag v-if="specSha256" size="small" type="info" class="mono" style="cursor: pointer" @click="copySpecHash">
              spec_sha256: {{ specSha256.slice(0, 16) }}… (点击复制)
            </el-tag>
          </div>
          <div style="display: flex; gap: 8px; flex-wrap: wrap">
            <el-input v-model="search" size="small" placeholder="搜索品种/币种..." clearable style="width: 170px" />
            <el-select v-model="profileFilter" size="small" style="width: 185px">
              <el-option label="全部波动画像" value="ALL" />
              <el-option label="HIGH_BETA_METAL" value="HIGH_BETA_METAL" />
              <el-option label="HIGH_BETA_CROSS" value="HIGH_BETA_CROSS" />
              <el-option label="LIQUID_MAJOR" value="LIQUID_MAJOR" />
              <el-option label="MEAN_REVERTING_CROSS" value="MEAN_REVERTING_CROSS" />
            </el-select>
            <el-button size="small" type="primary" @click="openModal(-1)">+ 新增品种</el-button>
          </div>
        </div>
      </template>

      <el-table :data="filteredRows" stripe size="small">
        <el-table-column prop="item.symbol" label="品种" width="95">
          <template #default="{ row }"><b>{{ row.item.symbol }}</b></template>
        </el-table-column>
        <el-table-column prop="item.assetClass" label="资产类别" width="100" />
        <el-table-column label="波动画像" width="180">
          <template #default="{ row }"><el-tag size="small" effect="dark">{{ row.item.profile }}</el-tag></template>
        </el-table-column>
        <el-table-column label="pipSize" width="90">
          <template #default="{ row }"><code class="mono">{{ row.item.pipSize }}</code></template>
        </el-table-column>
        <el-table-column prop="item.contractSize" label="合约规模" width="100" />
        <el-table-column prop="item.maxAbsoluteSpreadPips" label="点差上限(p)" width="100" />
        <el-table-column label="常态/恶劣滑点(p)" width="125">
          <template #default="{ row }">{{ row.item.defaultSlippageNormalPips }} / {{ row.item.defaultSlippageStressPips }}</template>
        </el-table-column>
        <el-table-column label="手续费($)" width="90">
          <template #default="{ row }">${{ row.item.commissionPerLotUsd }}</template>
        </el-table-column>
        <el-table-column label="关联新闻币种" min-width="115">
          <template #default="{ row }">{{ (row.item.affectedNewsCurrencies || []).join(', ') }}</template>
        </el-table-column>
        <el-table-column label="管理操作" width="145" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="openModal(row.idx)">编辑</el-button>
            <el-button link type="danger" size="small" @click="deleteInst(row.idx)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-dialog v-model="dialogOpen" :title="editIdx < 0 ? '新增品种规格' : `编辑品种规格 · ${form.symbol}`" width="640px">
      <el-form :model="form" label-position="top" size="small">
        <div class="grid-2">
          <el-form-item label="品种代码 (Symbol)">
            <el-input v-model="form.symbol" :disabled="editIdx >= 0" />
          </el-form-item>
          <el-form-item label="资产类别">
            <el-select v-model="form.assetClass" style="width: 100%">
              <el-option value="METAL" label="METAL" />
              <el-option value="FX_MAJOR" label="FX_MAJOR" />
              <el-option value="FX_CROSS" label="FX_CROSS" />
            </el-select>
          </el-form-item>
          <el-form-item label="波动画像 (InstrumentProfile)">
            <el-select v-model="form.profile" style="width: 100%">
              <el-option value="HIGH_BETA_METAL" label="HIGH_BETA_METAL" />
              <el-option value="HIGH_BETA_CROSS" label="HIGH_BETA_CROSS" />
              <el-option value="LIQUID_MAJOR" label="LIQUID_MAJOR" />
              <el-option value="MEAN_REVERTING_CROSS" label="MEAN_REVERTING_CROSS" />
            </el-select>
          </el-form-item>
          <el-form-item label="关联新闻币种 (逗号分隔)">
            <el-input v-model="form.newsText" />
          </el-form-item>
          <el-form-item label="基准货币 (Base)"><el-input v-model="form.baseCurrency" /></el-form-item>
          <el-form-item label="报价货币 (Quote)"><el-input v-model="form.quoteCurrency" /></el-form-item>
          <el-form-item label="标准大点 (pipSize)"><el-input-number v-model="form.pipSize" :step="0.0001" :precision="5" style="width: 100%" /></el-form-item>
          <el-form-item label="合约规模 (contractSize)"><el-input-number v-model="form.contractSize" :step="100" style="width: 100%" /></el-form-item>
          <el-form-item label="点差硬熔断上限 (pips)"><el-input-number v-model="form.maxAbsoluteSpreadPips" :step="0.5" style="width: 100%" /></el-form-item>
          <el-form-item label="双边手续费 ($/标准手)"><el-input-number v-model="form.commissionPerLotUsd" :step="0.5" style="width: 100%" /></el-form-item>
          <el-form-item label="常态单边滑点 (pips)"><el-input-number v-model="form.defaultSlippageNormalPips" :step="0.1" style="width: 100%" /></el-form-item>
          <el-form-item label="恶劣单边滑点 (pips)"><el-input-number v-model="form.defaultSlippageStressPips" :step="0.1" style="width: 100%" /></el-form-item>
          <el-form-item label="折算 USD 备用汇率"><el-input-number v-model="form.quoteToUsdFallbackRate" :step="0.01" :precision="4" style="width: 100%" /></el-form-item>
        </div>
      </el-form>
      <template #footer>
        <el-button @click="dialogOpen = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="saveModal">保存至 instruments.yaml</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { apiRequest } from '@/api/client';
import { getErrorMessage } from '@/utils/diagnostics';

const store = useAlpharsixStore();
const search = ref('');
const profileFilter = ref('ALL');
const dialogOpen = ref(false);
const editIdx = ref(-1);
const saving = ref(false);
const specSha256 = ref('');

async function loadSpecHash() {
  try {
    const res = await apiRequest<{ specSha256?: string }>('/instruments');
    specSha256.value = res.specSha256 || '';
  } catch {
    specSha256.value = '';
  }
}

async function copySpecHash() {
  if (!specSha256.value) return;
  try {
    await navigator.clipboard.writeText(specSha256.value);
    ElMessage.success('已复制完整 spec_sha256（可用于核对 SYMBOL.json）');
  } catch {
    ElMessage.info(specSha256.value);
  }
}

const form = reactive({
  symbol: '',
  assetClass: 'FX_MAJOR',
  profile: 'LIQUID_MAJOR',
  baseCurrency: 'EUR',
  quoteCurrency: 'USD',
  newsText: 'EUR,USD',
  pipSize: 0.0001,
  contractSize: 100000,
  quoteToUsdFallbackRate: 1.0,
  commissionPerLotUsd: 7.0,
  maxAbsoluteSpreadPips: 3.0,
  defaultSlippageNormalPips: 0.4,
  defaultSlippageStressPips: 0.8
});

const filteredRows = computed(() => {
  const q = search.value.trim().toUpperCase();
  return store.instruments
    .map((item, idx) => ({ item, idx }))
    .filter(({ item }) => {
      if (profileFilter.value !== 'ALL' && item.profile !== profileFilter.value) return false;
      if (q && !item.symbol.includes(q) && !(item.affectedNewsCurrencies || []).join(',').includes(q)) return false;
      return true;
    });
});

function openModal(idx: number) {
  editIdx.value = idx;
  if (idx < 0) {
    Object.assign(form, {
      symbol: '', assetClass: 'FX_MAJOR', profile: 'LIQUID_MAJOR', baseCurrency: 'EUR', quoteCurrency: 'USD',
      newsText: 'EUR,USD', pipSize: 0.0001, contractSize: 100000, quoteToUsdFallbackRate: 1.0,
      commissionPerLotUsd: 7.0, maxAbsoluteSpreadPips: 3.0, defaultSlippageNormalPips: 0.4, defaultSlippageStressPips: 0.8
    });
  } else {
    const d = store.instruments[idx];
    Object.assign(form, { ...d, newsText: (d.affectedNewsCurrencies || []).join(',') });
  }
  dialogOpen.value = true;
}

async function saveModal() {
  if (!form.symbol.trim()) {
    ElMessage.warning('品种代码不能为空');
    return;
  }
  const spec = {
    symbol: form.symbol.trim().toUpperCase(),
    assetClass: form.assetClass,
    profile: form.profile,
    baseCurrency: form.baseCurrency.trim().toUpperCase(),
    quoteCurrency: form.quoteCurrency.trim().toUpperCase(),
    affectedNewsCurrencies: form.newsText.split(',').map((s) => s.trim().toUpperCase()).filter(Boolean),
    pipSize: form.pipSize,
    contractSize: form.contractSize,
    quoteToUsdFallbackRate: form.quoteToUsdFallbackRate,
    commissionPerLotUsd: form.commissionPerLotUsd,
    maxAbsoluteSpreadPips: form.maxAbsoluteSpreadPips,
    defaultSlippageNormalPips: form.defaultSlippageNormalPips,
    defaultSlippageStressPips: form.defaultSlippageStressPips
  };
  const next = [...store.instruments];
  if (editIdx.value >= 0) next[editIdx.value] = spec;
  else next.push(spec);

  saving.value = true;
  try {
    await apiRequest('/instruments', 'PUT', { instruments: next });
    await Promise.all([store.refreshInstruments(), loadSpecHash()]);
    dialogOpen.value = false;
    ElMessage.success(`已保存品种 ${spec.symbol} 到 config/instruments.yaml`);
  } catch (e: unknown) {
    ElMessage.error(getErrorMessage(e));
  } finally {
    saving.value = false;
  }
}

async function deleteInst(idx: number) {
  const sym = store.instruments[idx].symbol;
  try {
    await ElMessageBox.confirm(`确认从 instruments.yaml 删除品种 ${sym} ？`, '删除确认', { type: 'warning' });
    const next = store.instruments.filter((_, i) => i !== idx);
    await apiRequest('/instruments', 'PUT', { instruments: next });
    await Promise.all([store.refreshInstruments(), loadSpecHash()]);
    ElMessage.success(`已删除品种 ${sym}`);
  } catch (e: unknown) {
    if (e !== 'cancel') ElMessage.error(getErrorMessage(e));
  }
}

onMounted(() => {
  void store.refreshInstruments();
  void loadSpecHash();
});
</script>

<style scoped>
.grid-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
</style>
