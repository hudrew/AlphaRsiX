<template>
  <div class="tab-body news-sources">
    <AdminPageHeader title="新闻源" subtitle="设置保存在服务端；测试与同步不会更改交易设置">
      <template #actions>
        <el-button size="small" :loading="loading" @click="load">刷新状态</el-button>
        <el-button size="small" type="primary" :disabled="!ready || working" @click="edit()">新增来源</el-button>
      </template>
    </AdminPageHeader>
    <el-alert v-if="error" :title="error" type="warning" :closable="false" show-icon />
    <el-alert v-if="feedback" :title="feedback" type="info" :closable="false" show-icon />
    <el-alert v-if="ready" title="金十和机构源仅保留原站入口；X、Telegram 需后台许可，密钥由管理员在服务端录入。" type="info" :closable="false" />
    <el-card v-if="ready" shadow="never" class="source-list">
      <el-empty v-if="!sources.length" description="还没有配置来源" />
      <div v-for="source in sources" :key="source.id" class="source-row">
        <div>
          <strong>{{ source.name }}</strong>
          <div class="source-meta">{{ nameOf(source.kind) }} · {{ source.enabled ? '已启用' : '已停用' }}
            <template v-if="source.kind === 'X' || source.kind === 'TELEGRAM'">
              · {{ source.credentialConfigured ? '凭据已设置' : '凭据未设置' }}
            </template>
          </div>
          <div class="source-meta">最近同步：{{ formatUtc(source.lastSuccessAt) === '--' ? '暂无' : formatUtc(source.lastSuccessAt) + ' UTC' }}</div>
        </div>
        <div>
          <el-tag size="small" effect="plain" :type="statusStyle(source.status)">{{ statusName(source.status) }}</el-tag>
          <p v-if="source.detail" class="source-meta">{{ source.detail }}</p>
        </div>
        <div class="source-actions">
          <el-button size="small" :disabled="working" @click="edit(source)">编辑</el-button>
          <el-button v-if="!linkOnly(source.kind)" size="small" :disabled="working" @click="run(source, 'test')">测试连接</el-button>
          <el-button v-if="!linkOnly(source.kind)" size="small" :disabled="working || !source.enabled" @click="run(source, 'sync')">立即同步</el-button>
          <el-button size="small" type="danger" plain :disabled="working" @click="remove(source)">删除</el-button>
        </div>
      </div>
    </el-card>
    <el-dialog v-model="dialog" :title="draft.version ? '编辑新闻源' : '新增新闻源'" width="min(560px, 95vw)"
      :close-on-click-modal="false" :before-close="beforeClose">
      <el-form label-position="top" @submit.prevent>
        <el-alert v-if="formError" :title="formError" type="warning" :closable="false" show-icon />
        <el-form-item label="来源类型">
          <el-select v-model="draft.kind" :disabled="working || draft.version > 0" @change="kindChanged">
            <el-option v-for="{ value, label } in NEWS_KINDS" :key="value" :value="value" :label="label" />
          </el-select>
        </el-form-item>
        <el-form-item label="显示名称"><el-input v-model.trim="draft.name" maxlength="80" /></el-form-item>
        <el-form-item v-if="hasUrl" :label="linkOnly(draft.kind) ? '原站 HTTPS 链接' : '获准的 HTTPS RSS 地址'">
          <el-input v-model.trim="draft.endpoint" maxlength="512" />
        </el-form-item>
        <el-form-item v-if="isSocial" :label="draft.kind === 'X' ? 'X 公开账号数字 ID' : 'Telegram 授权群／频道数字 ID'">
          <el-input v-model.trim="draft.account" maxlength="100" />
        </el-form-item>
        <el-form-item v-if="draft.kind === 'POLYMARKET'" label="Polymarket 市场 Slug">
          <el-input v-model.trim="draft.account" placeholder="从官方市场链接复制 Slug" maxlength="160" />
          <span class="source-meta">填写一个明确的黄金涨跌市场。固定官方接口，只读；不需要钱包、私钥或交易权限。</span>
        </el-form-item>
        <el-form-item v-if="draft.kind === 'KALSHI'" label="Kalshi 合约 Ticker">
          <el-input v-model.trim="draft.account" placeholder="输入准确的合约 Ticker（大写）" maxlength="160" />
          <span class="source-meta">配置指定黄金合约。固定官方只读接口，不需要账户凭据；按原合约题目显示「是／否」。</span>
        </el-form-item>
        <el-form-item v-if="isSocial || draft.kind === 'RSS'" label="授权记录引用（不要输入密钥或私有内容）">
          <el-input v-model.trim="draft.authorizationRef" maxlength="160" />
        </el-form-item>
        <el-form-item v-if="isSocial" label="服务端凭据引用（环境变量名）">
          <el-input v-model.trim="draft.credentialRef" placeholder="ALPHARSIX_NEWS_CREDENTIAL_..." maxlength="100" />
        </el-form-item>
        <template v-if="!linkOnly(draft.kind)">
          <el-form-item label="刷新间隔（秒）"><el-input-number v-model="draft.intervalSeconds" :min="60" :max="86400" :step="60" /></el-form-item>
          <el-form-item label="内容留存天数（不超过许可）"><el-input-number v-model="draft.retentionDays" :min="1" :max="isSocial || isPrediction ? 1 : 30" /></el-form-item>
          <el-form-item v-if="!isPrediction" label="包含词（逗号分隔，留空表示不限）"><el-input v-model="include" maxlength="600" /></el-form-item>
          <el-form-item v-if="!isPrediction" label="排除词（逗号分隔）"><el-input v-model="exclude" maxlength="600" /></el-form-item>
          <template v-if="draft.kind === 'X'">
            <el-form-item label="每日请求上限"><el-input-number v-model="draft.dailyLimit" :min="1" :max="10000" /></el-form-item>
            <el-form-item label="每月请求上限"><el-input-number v-model="draft.monthlyLimit" :min="1" :max="300000" /></el-form-item>
          </template>
          <el-form-item label="启用自动同步"><el-switch v-model="draft.enabled" /></el-form-item>
        </template>
      </el-form>
      <template #footer>
        <el-button :disabled="working" @click="dialog = false">取消</el-button>
        <el-button type="primary" :loading="working" @click="save">保存配置</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue';
import { ElMessageBox } from 'element-plus';
import AdminPageHeader from '@/components/AdminPageHeader.vue';
import { formatUtc } from '@/api/client';
import {
  NEWS_KINDS, checkNewsSource, deleteNewsSource, getNewsSources, saveNewsSource, safeNewsUrl,
  type NewsKind, type NewsSource, type NewsSourceInput,
} from '@/api/goldNews';

const sources = ref<NewsSource[]>([]);
const loading = ref(false);
const ready = ref(false);
const error = ref('');
const feedback = ref('');
const working = ref(false);
const dialog = ref(false);
const formError = ref('');
const include = ref('');
const exclude = ref('');
const editingId = ref('');
const draft = ref<NewsSourceInput>(empty());
function empty(): NewsSourceInput {
  return { name: '', kind: 'FED_RSS', endpoint: '', account: '', enabled: false, intervalSeconds: 300,
    includeKeywords: [], excludeKeywords: [], dailyLimit: null, monthlyLimit: null, version: 0,
    authorizationRef: '', credentialRef: '', retentionDays: 30 };
}
function linkOnly(kind: NewsKind) {
  return kind === 'LINK' || kind === 'JIN10' || kind === 'PAID' || kind === 'PREDICTION_LINK';
}
const hasUrl = computed(() => draft.value.kind === 'RSS' || linkOnly(draft.value.kind));
const isPrediction = computed(() => draft.value.kind === 'POLYMARKET' || draft.value.kind === 'KALSHI');
const isSocial = computed(() => draft.value.kind === 'X' || draft.value.kind === 'TELEGRAM');
function nameOf(kind: NewsKind) {
  return NEWS_KINDS.find(k => k.value === kind)?.label ?? kind;
}
function statusName(status: string) {
  return ({
    ACTIVE: '同步正常', READY: '就绪', OK: '成功', HEALTHY: '同步正常', DISABLED: '已停用', LINK_ONLY: '仅原站',
    AUTH_REQUIRED: '待授权', UNAUTHORIZED: '权限失效', RATE_LIMITED: '限流', BUDGET_PAUSED: '预算暂停',
    BUDGET_EXHAUSTED: '预算暂停', BUDGET_LIMIT: '预算暂停', NOT_CHECKED: '尚未检查',
    NO_ITEMS: '暂无新资讯', IN_PROGRESS: '执行中', UNSUPPORTED: '未授权接入', STALE: '内容过期', UNKNOWN: '未知', ERROR: '同步失败',
    UNAVAILABLE: '不可用', NEVER_SYNCED: '尚未同步', WAITING: '待同步', FAILED: '同步失败',
  } as Record<string, string>)[status] ?? ('状态：' + status);
}
function statusStyle(status: string): 'info' | 'success' | 'warning' {
  if (['ACTIVE', 'OK', 'HEALTHY'].includes(status)) return 'success';
  if (['DISABLED', 'LINK_ONLY', 'UNKNOWN', 'NEVER_SYNCED', 'WAITING', 'READY'].includes(status)) return 'info';
  return 'warning';
}
let controller: AbortController | undefined;
let disposed = false;
const statusOf = (cause: unknown) => (cause as { status?: number }).status;
function clearOnDenial(cause: unknown) {
  if ([401, 403].includes(statusOf(cause) ?? 0)) {
    sources.value = [];
    ready.value = false;
    dialog.value = false;
    error.value = '需要管理员权限查看和修改新闻源。';
    return true;
  }
  return false;
}
async function load() {
  if (disposed || controller) return;
  const read = new AbortController();
  controller = read;
  loading.value = true;
  const timer = window.setTimeout(() => read.abort(), 10_000);
  try {
    const result = await getNewsSources(read.signal);
    if (disposed) return;
    sources.value = result.sources;
    ready.value = true;
    error.value = '';
  } catch (cause) {
    if (disposed) return;
    if (!clearOnDenial(cause)) error.value = '无法读取新闻源；现有配置未被重置。';
  } finally {
    window.clearTimeout(timer);
    if (controller === read) controller = undefined;
    if (!disposed) loading.value = false;
  }
}
onMounted(load);
onUnmounted(() => { disposed = true; controller?.abort(); });
function kindChanged() {
  draft.value.endpoint = '';
  draft.value.account = '';
  draft.value.credentialRef = '';
  draft.value.authorizationRef = '';
  draft.value.enabled = false;
  draft.value.retentionDays = isSocial.value || isPrediction.value ? 1 : 30;
  draft.value.dailyLimit = draft.value.kind === 'X' ? 300 : null;
  draft.value.monthlyLimit = draft.value.kind === 'X' ? 9000 : null;
}
function edit(source?: NewsSource) {
  formError.value = '';
  if (source) {
    const { id, name, kind, endpoint, account, enabled, intervalSeconds, includeKeywords,
      excludeKeywords, dailyLimit, monthlyLimit, version, credentialRef, authorizationRef, retentionDays } = source;
    draft.value = { name, kind, endpoint: endpoint ?? '', account: account ?? '', enabled, intervalSeconds,
      dailyLimit, monthlyLimit, includeKeywords, excludeKeywords, version, credentialRef: credentialRef ?? '',
      authorizationRef: authorizationRef ?? '', retentionDays: retentionDays ?? (['X', 'TELEGRAM', 'POLYMARKET', 'KALSHI'].includes(kind) ? 1 : 30) };
    editingId.value = id;
    include.value = (includeKeywords ?? []).join('，');
    exclude.value = (excludeKeywords ?? []).join('，');
  } else {
    draft.value = empty();
    editingId.value = 'source-' + Array.from(crypto.getRandomValues(new Uint8Array(12)), v => v.toString(16).padStart(2, '0')).join('');
    include.value = exclude.value = '';
  }
  dialog.value = true;
}
function beforeClose(done: () => void) { if (!working.value) done(); }
function words(raw: string) {
  return [...new Set(raw.split(/[,，]/u).map(v => v.trim()).filter(Boolean))];
}
async function save() {
  if (working.value) return;
  const input = { ...draft.value, includeKeywords: words(include.value), excludeKeywords: words(exclude.value) };
  formError.value = '';
  if (!input.name) { formError.value = '请填写名称。'; return; }
  if (hasUrl.value && !safeNewsUrl(input.endpoint)) { formError.value = '请填写有效的 HTTPS 地址。'; return; }
  if (linkOnly(input.kind)) input.enabled = false;
  if (input.kind === 'KALSHI' && (input.account.length > 160 || !/^[A-Z0-9]+(?:-[A-Z0-9]+)*$/.test(input.account))) {
    formError.value = '请填写准确的大写合约 Ticker，不要粘贴整个网址。';
    return;
  }
  if (input.kind === 'POLYMARKET') {
    if (input.account.length > 160 || !/^[a-z0-9]+(?:-[a-z0-9]+)*$/.test(input.account)) {
      formError.value = '请填写有效的市场 Slug，不要粘贴完整网址。';
      return;
    }
  }
  if (isPrediction.value) {
    input.includeKeywords = [];
    input.excludeKeywords = [];
  }
  working.value = true;
  try {
    await saveNewsSource(editingId.value, input);
    if (disposed) return;
    dialog.value = false;
    feedback.value = '配置已保存。';
    await load();
  } catch (cause) {
    if (disposed || clearOnDenial(cause)) return;
    formError.value = statusOf(cause) === 409 ? '配置已在别处更新，当前草稿未保存。请记录改动后关闭并重新载入。'
      : '保存失败，旧配置未重置。请检查来源、授权和设置后重试。';
  } finally { working.value = false; }
}
async function run(source: NewsSource, action: 'test' | 'sync') {
  if (working.value) return;
  if (source.kind === 'X' || source.kind === 'PAID') {
    const yes = await ElMessageBox.confirm('调用将占用来源请求额度，并可能产生费用。是否继续？', '确认调用', { type: 'warning' }).then(() => true, () => false);
    if (!yes || working.value || disposed) return;
  }
  working.value = true;
  feedback.value = '';
  try {
    const outcome = await checkNewsSource(source.id, action);
    if (disposed) return;
    feedback.value = statusName(outcome.status) + (outcome.detail ? '：' + outcome.detail : '');
    await load();
  } catch (cause) {
    if (!disposed && !clearOnDenial(cause)) feedback.value = '未确认操作结果，请先刷新状态，再决定是否重试。';
  } finally { working.value = false; }
}
async function remove(source: NewsSource) {
  if (working.value) return;
  const yes = await ElMessageBox.confirm('删除会停用此来源并清理其资讯。确定删除？', '删除新闻源', { type: 'warning' }).then(() => true, () => false);
  if (!yes || working.value || disposed) return;
  working.value = true;
  try {
    await deleteNewsSource(source.id, source.version);
    if (disposed) return;
    sources.value = sources.value.filter(row => row.id !== source.id);
    feedback.value = '来源已删除。';
    await load();
  } catch (cause) {
    if (!disposed && !clearOnDenial(cause)) feedback.value = '删除未确认。请刷新新闻源状态。';
  } finally { working.value = false; }
}
</script>

<style scoped>
.news-sources { display: grid; gap: 12px; min-width: 0; }
.source-row { display: grid; grid-template-columns: minmax(0,1fr) minmax(100px,1fr) auto; gap: 12px; padding: 10px 0; border-bottom: 1px solid var(--border-hairline); overflow-wrap: anywhere; }
.source-row:last-child { border-bottom: 0; }
.source-meta { color: var(--text-tertiary); font-size: 12px; margin: 4px 0 0; }
.source-actions { display: flex; align-items: start; gap: 6px; flex-wrap: wrap; }
.source-actions :deep(.el-button) { margin: 0; }
@media (max-width: 850px) { .source-row { grid-template-columns: minmax(0,1fr) minmax(0,1fr); } .source-actions { grid-column: 1 / -1; } }
</style>
