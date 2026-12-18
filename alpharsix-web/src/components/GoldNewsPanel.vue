<template>
  <div class="news-panel">
    <AdminPageHeader title="黄金资讯" subtitle="黄金现货与宏观驱动资讯 · 仅供研判">
      <template #actions>
        <el-button size="small" :loading="loading" @click="refresh">刷新列表</el-button>
        <el-button size="small" :icon="Setting" aria-label="配置新闻源" title="配置新闻源" @click="openSettings" />
      </template>
    </AdminPageHeader>
    <el-alert v-if="error" :title="error" type="warning" show-icon :closable="false" />
    <el-tabs v-model="section">
      <el-tab-pane label="资讯流" name="articles">
        <el-card shadow="never">
      <el-alert v-if="articleWarning" :title="articleWarning" class="source-warning" type="warning" show-icon :closable="false" />
      <div class="news-filters">
        <el-select v-model="filters.group" aria-label="资讯分类">
          <el-option label="全部类别" value="" />
          <el-option v-for="(label, value) in groupLabels" :key="value" :value="value" :label="label" />
        </el-select>
        <el-select v-model="filters.source" aria-label="资讯来源">
          <el-option label="全部来源" value="" />
          <el-option v-for="[value, label] in sources" :key="value" :value="value" :label="label" />
        </el-select>
        <el-select v-model="filters.language" aria-label="资讯语言">
          <el-option label="全部语言" value="" />
          <el-option v-for="value in languages" :key="value" :value="value" :label="value" />
        </el-select>
        <el-select v-model="filters.range" aria-label="资讯时间范围">
          <el-option label="不限时间" :value="0" />
          <el-option label="最近 1 天" :value="1" />
          <el-option label="最近 7 天" :value="7" />
        </el-select>
        <el-input v-model="filters.keywords" clearable placeholder="黄金、CPI、非农…" aria-label="搜索资讯关键词" />
      </div>
      <p v-if="lastRead" class="news-muted">最近读到列表：{{ showTime(lastRead) }} UTC；不代表上游已发布新消息。</p>
      <div v-loading="loading">
        <el-empty v-if="!loading && !filtered.length"
          :description="error ? '暂无可显示的资讯快照' : articleWarning ? '暂无可显示的资讯，部分来源尚未正常同步' : '此筛选条件下暂无资讯'" />
        <ul v-else class="news-rows" aria-label="黄金资讯列表">
          <li v-for="item in filtered" :key="item.sourceId + ':' + item.id" class="news-row">
            <div class="news-time">
              <span>发布 {{ showTime(item.publishedAt) }}</span>
              <span>入库 {{ showTime(item.receivedAt) }}</span>
            </div>
            <div class="news-copy">
              <button type="button" class="news-title" @click="selected = item">{{ item.title }}</button>
              <div class="news-labels">
                <el-tag size="small" effect="plain">{{ groupLabels[newsGroup(item)] }}</el-tag>
                <el-tag v-if="item.category" size="small" type="info" effect="plain">{{ item.category }}</el-tag>
                <span>{{ item.sourceName }}<template v-if="item.language"> · {{ item.language }}</template></span>
              </div>
            </div>
            <el-link v-if="safeNewsUrl(item.url)" :href="safeNewsUrl(item.url)" target="_blank" rel="noopener noreferrer">原文</el-link>
          </li>
        </ul>
      </div>
      <div v-if="newsLinks.length" class="news-labels">
        <span class="news-muted">仅原站：</span>
        <el-link v-for="link in newsLinks" :key="link.id" :href="link.url" target="_blank" rel="noopener noreferrer">{{ link.name }}</el-link>
      </div>
        </el-card>
      </el-tab-pane>
      <el-tab-pane label="预测市场" name="predictions" lazy>
        <el-card shadow="never">
          <el-alert title="预测市场报价仅供观察，不是黄金涨跌的事实概率；请以该市场的题目、截止时间和结算规则为准。不提供交易功能。" type="info" :closable="false" />
          <el-alert v-if="predictionWarning" :title="predictionWarning" class="source-warning" type="warning" show-icon :closable="false" />
          <el-empty v-if="!predictions.length" description="没有可展示的黄金预测市场。来源未配置、不可用或无有效数据时不会估算报价。" />
          <ul v-else class="news-rows" aria-label="黄金预测市场列表">
            <li v-for="prediction in predictions" :key="prediction.sourceId + ':' + prediction.id" class="prediction-row">
              <div class="news-copy">
                <strong>{{ prediction.title }}</strong>
                <div class="news-labels">
                  <el-tag size="small" effect="plain" type="info">{{ marketState(prediction.market.state) }}</el-tag>
                  <span>{{ prediction.sourceName }} · {{ prediction.market.quoteType === 'BID_ASK_MIDPOINT' ? '买卖价中点' : '市场报价快照' }}</span>
                  <span v-if="prediction.market.deadline">截止 {{ showTime(prediction.market.deadline) }} UTC</span>
                </div>
              </div>
              <div class="prediction-prices" v-if="marketIsOpen(prediction.market.state)">
                <span>{{ marketOutcomeLabels(prediction)[0] }} <strong>{{ marketPrice(prediction.market.up) }}</strong></span>
                <span>{{ marketOutcomeLabels(prediction)[1] }} <strong>{{ marketPrice(prediction.market.down) }}</strong></span>
              </div>
              <span v-else class="news-muted">不展示有效报价</span>
              <div class="news-time">
                <span>上游更新时间 {{ showTime(prediction.market.updatedAt) }}</span>
                <span>读取 {{ showTime(prediction.receivedAt) }}</span>
              </div>
              <el-link v-if="safeNewsUrl(prediction.url)" :href="safeNewsUrl(prediction.url)" target="_blank" rel="noopener noreferrer">原市场与规则</el-link>
            </li>
          </ul>
          <div v-if="predictionLinks.length" class="news-labels">
            <span class="news-muted">预测参考 · 仅原站，不同步报价：</span>
            <el-link v-for="link in predictionLinks" :key="link.id" :href="link.url" target="_blank" rel="noopener noreferrer">{{ link.name }}</el-link>
          </div>
        </el-card>
      </el-tab-pane>
    </el-tabs>
    <el-drawer :model-value="!!selected" size="min(480px, 100%)" title="资讯详情" @close="selected = null">
      <template v-if="selected">
        <h3>{{ selected.title }}</h3>
        <p>{{ selected.sourceName }} · {{ groupLabels[newsGroup(selected)] }}</p>
        <p>发布时间：{{ showTime(selected.publishedAt) }} UTC</p>
        <p>首次入库：{{ showTime(selected.receivedAt) }} UTC</p>
        <el-link v-if="safeNewsUrl(selected.url)" :href="safeNewsUrl(selected.url)" target="_blank" rel="noopener noreferrer">查看原文</el-link>
      </template>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, onUnmounted, reactive, ref } from 'vue';
import { useRouter } from 'vue-router';
import { Setting } from '@element-plus/icons-vue';
import AdminPageHeader from '@/components/AdminPageHeader.vue';
import { formatUtc } from '@/api/client';
import { getNewsItems, marketOutcomeLabels, marketPrice, newsGroup, safeNewsUrl, searchNews, type NewsGroup, type NewsItem, type NewsOriginalLink, type NewsFeedStatus, type GoldPrediction } from '@/api/goldNews';
import { usePolling } from '@/composables/usePolling';

const router = useRouter();
const groupLabels: Record<NewsGroup, string> = { official: '官方发布', media: '财经快讯', social: '社交观点' };
const items = ref<NewsItem[]>([]);
const section = ref('articles');
const predictions = ref<GoldPrediction[]>([]);
function marketIsOpen(state: string): boolean {
  return ['OPEN', 'ACTIVE'].includes(state?.toUpperCase());
}
function marketState(state: string): string {
  if (marketIsOpen(state)) return '开放';
  return ({
    CLOSED: '已关闭', RESOLVED: '已结算', PAUSED: '暂停', STALE: '报价过期', UNKNOWN: '状态未知',
    UNAVAILABLE: '不可用', INACTIVE: '未开放',
  } as Record<string, string>)[state?.toUpperCase()] ?? '状态未知';
}
const statuses = ref<NewsFeedStatus[]>([]);
const links = ref<NewsOriginalLink[]>([]);
const newsLinks = computed(() => links.value.filter(link => link.kind !== 'PREDICTION_LINK'));
const predictionLinks = computed(() => links.value.filter(link => link.kind === 'PREDICTION_LINK'));
const selected = ref<NewsItem | null>(null);
const loading = ref(false);
const error = ref('');
const lastRead = ref(0);
const filters = reactive({ group: '' as '' | NewsGroup, source: '', language: '', range: 0, keywords: '' });
const isPredictionSource = (source: NewsFeedStatus) => source.kind === 'POLYMARKET' || source.kind === 'KALSHI';
const articleStatuses = computed(() => statuses.value.filter(source => !isPredictionSource(source)));
const sources = computed(() => [...new Map([
  ...articleStatuses.value.map(source => [source.sourceId, source.sourceName] as const),
  ...items.value.map(item => [item.sourceId, item.sourceName] as const),
])]);
const statusLabels: Record<string, string> = {
  NOT_CHECKED: '尚未同步', AUTH_REQUIRED: '待授权', BUDGET_LIMIT: '预算已达上限',
  RATE_LIMITED: '被限流', STALE: '同步已过期', ERROR: '同步失败', UNSUPPORTED: '暂不支持',
  INVALID_SOURCE: '来源无效', DATA_GAP: '存在采集缺口', UNKNOWN: '状态未知',
};
function unhealthy(sources: NewsFeedStatus[]): string {
  const affected = sources.filter(source => !['OK', 'NO_ITEMS', 'IN_PROGRESS'].includes(source.status));
  if (!affected.length) return '';
  const headline = affected.length === sources.length ? '当前来源尚未正常同步' : '部分来源尚未正常同步';
  const summary = affected.slice(0, 3).map(source => {
    const reason = statusLabels[source.status] ?? '状态未知';
    const last = source.lastSuccessAt ? '，上次成功 ' + showTime(source.lastSuccessAt) + ' UTC' : '';
    return source.sourceName + '（' + reason + last + '）';
  });
  return headline + '：' + summary.join('；') + (affected.length > 3 ? '；另有 ' + (affected.length - 3) + ' 个来源' : '');
}
const articleWarning = computed(() => unhealthy(articleStatuses.value.filter(source =>
  (!filters.source || source.sourceId === filters.source) && (!filters.group || newsGroup(source) === filters.group))));
const predictionWarning = computed(() => unhealthy(statuses.value.filter(isPredictionSource)));
const languages = computed(() => [...new Set(items.value.map(item => item.language).filter((v): v is string => !!v))]);
const filtered = computed(() => searchNews(items.value, filters, lastRead.value || Date.now()));
function showTime(value?: string | number | null) {
  const result = formatUtc(value);
  return result === '--' ? '未知' : result;
}
function openSettings() {
  void router.push({ path: '/external-sources', query: { tab: 'news' } });
}
let request: AbortController | undefined;
async function refresh() {
  if (request) return;
  const controller = new AbortController();
  request = controller;
  loading.value = true;
  const timeout = window.setTimeout(() => controller.abort(), 10_000);
  try {
    const result = await getNewsItems(controller.signal);
    if (request !== controller) return;
    items.value = result.items;
    predictions.value = result.predictions ?? [];
    statuses.value = result.statuses ?? [];
    links.value = (result.links ?? []).filter(link => safeNewsUrl(link.url));
    if (selected.value) {
      const old = selected.value;
      selected.value = result.items.find(item => item.sourceId === old.sourceId && item.id === old.id) ?? null;
    }
    error.value = '';
    lastRead.value = Date.now();
  } catch (cause) {
    if (request !== controller) return;
    predictions.value = [];
    statuses.value = [];
    const { status } = cause as { status?: number };
    if (status === 401 || status === 403) {
      items.value = [];
      links.value = [];
      selected.value = null;
      lastRead.value = 0;
      error.value = '没有资讯读取权限，请重新登录或联系管理员。';
    } else {
      error.value = lastRead.value ? '读取失败，仍显示上一次读取的列表。' : '暂时无法读取资讯，请重试。';
      // Restricted social messages must not remain in a stale browser snapshot.
      items.value = items.value.filter(item => item.kind === 'FED_RSS' || item.kind === 'BLS_RSS' || item.kind === 'CN_NBS_RSS');
      if (selected.value && !items.value.some(item => item.sourceId === selected.value?.sourceId && item.id === selected.value?.id)) selected.value = null;
    }
  } finally {
    window.clearTimeout(timeout);
    if (request === controller) {
      request = undefined;
      loading.value = false;
    }
  }
}
usePolling(() => {
  if (document.visibilityState !== 'hidden') return refresh();
}, 30_000);
onUnmounted(() => {
  const active = request;
  request = undefined;
  active?.abort();
});
</script>

<style scoped>
.news-panel { display: grid; gap: 12px; min-width: 0; }
.news-filters { display: grid; grid-template-columns: repeat(4, minmax(110px, 1fr)) minmax(160px, 1.5fr); gap: 8px; }
.news-rows { list-style: none; margin: 0 0 12px; padding: 0; }
.news-row { display: grid; grid-template-columns: 178px minmax(0,1fr) auto; gap: 12px; align-items: center; padding: 12px 0; border-bottom: 1px solid var(--border-hairline); }
.news-copy { min-width: 0; overflow-wrap: anywhere; }
.prediction-row { display: grid; grid-template-columns: minmax(0,1fr) auto minmax(125px, auto) auto; gap: 12px; align-items: center; padding: 12px 0; border-bottom: 1px solid var(--border-hairline); }
.prediction-prices { display: flex; flex-wrap: wrap; gap: 4px 16px; white-space: nowrap; }
.prediction-prices strong { font-variant-numeric: tabular-nums; }
@media (max-width: 850px) {
  .prediction-row { grid-template-columns: minmax(0,1fr) auto; }
  .prediction-row .news-copy { grid-column: 1 / -1; }
}
.news-title { color: var(--text-primary); background: none; border: 0; padding: 0; font: inherit; font-weight: 600; text-align: left; cursor: pointer; overflow-wrap: anywhere; }
.news-title:hover { text-decoration: underline; }
.news-labels { display: flex; align-items: center; flex-wrap: wrap; gap: 6px 10px; margin-top: 4px; }
.source-warning { margin-bottom: 8px; }
.news-muted, .news-time, .news-labels { color: var(--text-tertiary); font-size: 12px; }
.news-time { display: grid; gap: 3px; }
@media (max-width: 1000px) { .news-filters { grid-template-columns: repeat(2, minmax(0,1fr)); } }
@media (max-width: 640px) {
  .news-row { grid-template-columns: minmax(0,1fr) auto; }
  .news-time { grid-column: 1 / -1; display: flex; flex-wrap: wrap; gap: 4px 8px; }
}
</style>
