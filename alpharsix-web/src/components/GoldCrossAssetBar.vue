<template>
  <section class="gold-cross" aria-label="黄金关联行情" data-testid="gold-cross-asset">
    <header class="cross-header">
      <div class="cross-heading">
        <strong>黄金关联行情</strong>
        <span class="cross-muted">涨跌是关联品种本身的变化，不代表黄金方向。</span>
      </div>
      <div class="cross-controls">
        <label class="sr-only" for="cross-window">涨跌计算窗口</label>
        <select id="cross-window" v-model="selectedWindow" class="cross-select">
          <option value="session">较前收盘 / 结算</option>
          <option value="5">近 5 分钟</option>
          <option value="15">近 15 分钟</option>
          <option value="60">近 1 小时</option>
        </select>
        <el-button size="small" :loading="running" @click="runOnce">刷新</el-button>
      </div>
    </header>
    <p v-if="notice" class="cross-notice" role="status">{{ notice }}</p>
    <div class="ingress-summary cross-muted" aria-label="跨资产采集状态">
      <span>采集：{{ ingressLabel }}</span>
      <span v-if="diagnostics?.publicationAgeMs != null"> · 最近发布距今 {{ ageLabel(diagnostics.publicationAgeMs) }}</span>
      <span v-if="diagnostics?.rejectedRows"> · {{ diagnostics.rejectedRows }} 项未通过校验</span>
    </div>
    <ul class="quote-grid" aria-label="关联品种报价">
      <li v-for="item in rows" :key="item.id" class="quote-tile" :data-asset="item.id">
        <details>
          <summary :aria-label="item.title + '报价详情'" class="quote-summary">
            <div class="quote-head">
              <span class="quote-title">{{ item.title }}</span>
              <span :class="['quote-status', { 'quote-live': item.quoteState === 'LIVE' }]">
                {{ STATE_LABELS[item.quoteState] }}
              </span>
            </div>
            <div class="quote-prices mono">
              <span class="quote-value">{{ item.value }}</span>
              <span :class="['quote-move', item.tone]" :title="item.moveHint">{{ item.move }}</span>
            </div>
            <div class="cross-muted quote-time">
              <span>{{ item.instrument }}</span> · {{ item.shortTime }}
            </div>
          </summary>
          <dl class="quote-details">
            <dt>来源</dt><dd>{{ item.quote?.source || '未知' }}</dd>
            <dt>合约</dt><dd>{{ item.quote?.contract || '未配置' }}</dd>
            <dt>报价时间</dt><dd>{{ utc(item.quote?.quoteTimeUtcMs) }}</dd>
            <dt>收到时间</dt><dd>{{ utc(item.quote?.receivedAtUtcMs) }}</dd>
            <dt>可用时间</dt><dd>{{ utc(item.quote?.availableAtUtcMs) }}</dd>
            <dt>涨跌基准</dt><dd>{{ item.reference }}</dd>
            <dt>采集诊断</dt><dd>{{ item.diagnostic }}</dd>
            <template v-if="item.diagnosticAge != null">
              <dt>报价距今</dt><dd>{{ ageLabel(item.diagnosticAge) }}</dd>
            </template>
          </dl>
        </details>
      </li>
    </ul>
    <section class="shadow-area" aria-label="黄金多周期影子预测">
      <header class="shadow-heading">
        <strong>黄金影子预测</strong>
        <span class="cross-muted">仅研究观察，不是已验证信号。</span>
      </header>
      <ul class="shadow-grid">
        <li v-for="p in shadows" :key="p.horizonMinutes" :data-horizon="p.horizonMinutes" class="shadow-row">
          <details>
            <summary class="shadow-summary">
              <span>{{ p.horizonMinutes === 60 ? '未来 1 小时' : '未来 ' + p.horizonMinutes + ' 分钟' }}</span>
              <span class="shadow-state">{{ shadowLabel(p) }}</span>
            </summary>
            <div class="cross-muted shadow-detail">
              <p>{{ !usable ? '无法确认当前快照，暂停显示方向。' : p.reason || '尚无可供展示的独立验证结果。' }}</p>
              <p v-if="usable && p.issuedAtUtcMs && p.maturityUtcMs">发出 {{ utc(p.issuedAtUtcMs) }} · 到期 {{ utc(p.maturityUtcMs) }}</p>
              <ul v-if="usable && p.drivers.length"><li v-for="(driver, index) in p.drivers" :key="index">{{ driver }}</li></ul>
            </div>
          </details>
        </li>
      </ul>
    </section>
  </section>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, shallowRef } from 'vue';
import { usePolling } from '@/composables/usePolling';
import {
  crossAssetDefinitions, crossHorizons, getCrossSnapshot, INGRESS_STATES, INGRESS_REASONS,
  type CrossQuote, type CrossShadow, type CrossSnapshot, type CrossWindow, type QuoteState,
} from '@/api/crossAssets';

const STATE_LABELS: Record<QuoteState, string> = {
  LIVE: '实时', DELAYED: '延迟', STALE: '过期', CLOSED: '休市', UNKNOWN: '未知', OFFLINE: '断源',
};
const KINDS: Record<string, string> = {
  CASH_INDEX: '美元现货指数', DX_FUTURES: 'DX 美元期货', USD_PROXY: '美元代理（非 DXY）',
  NOMINAL_YIELD: '名义收益率', ZN_FUTURES: 'ZN 期货价格（非收益率）',
  SPOT: '现货', XAGUSD_CFD: '白银 CFD', SI_FUTURES: 'SI 白银期货', CL_FUTURES: 'CL 原油期货', WTI_CFD: '原油 CFD',
  NDX_INDEX: 'NDX 现货指数', NQ_FUTURES: 'NQ 期货', NAS100_CFD: 'NAS100 CFD', MACRO_CACHE: '宏观缓存',
};
const REFERENCES: Record<string, string> = {
  PREVIOUS_SESSION_CLOSE: '上一个交易日收盘',
  PREVIOUS_SETTLEMENT: '上一个交易日结算',
  provider_previous_close: '上游上一收盘价',
};
const POLL_MS = 3_000;
const BROWSER_MAX_AGE_MS = 12_000;
const MARKET_MAX_AGE_MS = 20_000;
const selectedWindow = ref<CrossWindow>('session');
const snapshot = shallowRef<CrossSnapshot | null>(null);
const error = ref('');
const visible = ref(typeof document === 'undefined' || document.visibilityState !== 'hidden');
const receivedOnBrowser = ref(0);
const now = ref(Date.now());
let request: AbortController | null = null;
let disposed = false;
let ticker: number | undefined;

const usable = computed(() => !!snapshot.value && !error.value && visible.value
  && now.value - receivedOnBrowser.value <= BROWSER_MAX_AGE_MS
  && !!snapshot.value.asOfUtcMs && now.value - snapshot.value.asOfUtcMs <= MARKET_MAX_AGE_MS
  && snapshot.value.asOfUtcMs - now.value <= 5_000);
const notice = computed(() => error.value || (!snapshot.value ? (running.value ? '正在读取关联行情…' : '暂无可信关联行情。') :
  !snapshot.value.asOfUtcMs ? '尚无可信报价源，不判断黄金走势。' :
  !usable.value ? '仅供查阅：这是旧快照或延迟数据，不显示实时状态及预测方向。' : ''));

// A successful read may carry valid diagnostics even when its market payload is absent or old.
const diagnostics = computed(() => snapshot.value?.ingress && !error.value && visible.value
  && now.value - receivedOnBrowser.value <= BROWSER_MAX_AGE_MS ? snapshot.value.ingress : null);
const ingressLabel = computed(() => diagnostics.value ? INGRESS_STATES[diagnostics.value.state] : '状态未知');

function ageLabel(ms: number): string {
  const seconds = Math.floor((ms + Math.max(0, now.value - receivedOnBrowser.value)) / 1000);
  if (seconds < 1) return '不足 1 秒';
  if (seconds < 60) return seconds + ' 秒';
  if (seconds < 3600) return Math.floor(seconds / 60) + ' 分钟';
  return Math.floor(seconds / 3600) + ' 小时';
}

function utc(ms?: number | null): string {
  return ms ? new Date(ms).toISOString().slice(0, 19).replace('T', ' ') + ' UTC' : '未知';
}
function shortUtc(ms?: number | null): string {
  return ms ? new Date(ms).toISOString().slice(11, 19) + ' UTC' : '报价时间未知';
}
function withPlus(n: number, decimals: number): string {
  const rounded = Number(n.toFixed(decimals));
  return (rounded > 0 ? '+' : '') + rounded.toFixed(decimals);
}
function originalValue(q?: CrossQuote): string {
  if (q?.value == null) return '—';
  return q.value.toFixed(q.unit === '%' ? 3 : 2) + (q.unit === '%' ? '%' : q.unit === 'USD' ? ' USD' : '');
}

const rows = computed(() => crossAssetDefinitions.map(def => {
  const q = snapshot.value?.quotes.find(x => x.id === def.id);
  const diag = diagnostics.value?.quotes.find(x => x.id === def.id);
  const choice = q && (selectedWindow.value === 'session' ? q : q.windows[selectedWindow.value]);
  const currentState: QuoteState = !q ? 'UNKNOWN' : !usable.value && q.state === 'LIVE' ? 'STALE' : q.state;
  const moveState = choice?.state;
  const hasMove = q && choice && q.changeUnit && choice.change != null
    && !['UNKNOWN', 'OFFLINE'].includes(currentState) && !['UNKNOWN', 'OFFLINE'].includes(moveState || 'UNKNOWN');
  const colored = !!hasMove && usable.value && moveState === 'LIVE' && currentState === 'LIVE';
  const n = choice?.change ?? 0;
  const tone = !colored || Math.abs(n) < 0.005 ? '' : n > 0 ? 'quote-up' : 'quote-down';
  const prefix = !hasMove || Math.abs(n) < 0.005 ? '' : n > 0 ? '↑ ' : '↓ ';
  const unit = q?.changeUnit === 'bp' ? ' bp' : '%';
  return {
    ...def,
    quote: q,
    quoteState: currentState,
    instrument: q ? KINDS[q.kind] || q.name || '报价口径未知' : '待接入',
    value: originalValue(q),
    move: hasMove ? prefix + withPlus(n, 2) + unit : '—',
    moveHint: moveState ? STATE_LABELS[moveState] : '计算窗口数据不足',
    tone,
    shortTime: shortUtc(q?.quoteTimeUtcMs),
    diagnostic: diag ? INGRESS_REASONS[diag.reason] : '暂不可用',
    diagnosticAge: diag?.quoteAgeMs ?? null,
    reference: !q ? '未知' : selectedWindow.value === 'session' ? REFERENCES[q.reference] || '未确认' :
      selectedWindow.value === '60' ? '近 1 小时' : '近 ' + selectedWindow.value + ' 分钟',
  };
}));
const shadows = computed(() => snapshot.value?.predictions || crossHorizons.map(horizonMinutes => ({
  horizonMinutes, state: 'SHADOW_PENDING', reason: '', bias: '', issuedAtUtcMs: null, maturityUtcMs: null, drivers: [],
})));
function shadowLabel(p: CrossShadow): string {
  if (!usable.value) return '暂不判断';
  if (p.state === 'HALT') return '保护状态 · 暂停';
  if (p.state === 'SHADOW_READY' && p.maturityUtcMs !== null && now.value < p.maturityUtcMs) {
    if (['BULLISH', 'UP'].includes(p.bias)) return '观察偏多';
    if (['BEARISH', 'DOWN'].includes(p.bias)) return '观察偏空';
    if (['NEUTRAL', 'FLAT'].includes(p.bias)) return '观察震荡';
  }
  if (p.state === 'SHADOW_PENDING') return '未开始';
  return '证据不足';
}

const { running, runOnce } = usePolling(async () => {
  if (!visible.value || disposed) return;
  const current = new AbortController();
  request = current;
  let timeout = false;
  const deadline = window.setTimeout(() => { timeout = true; current.abort(); }, 6000);
  try {
    const next = await getCrossSnapshot(current.signal);
    if (request !== current || disposed || current.signal.aborted || !visible.value) return;
    const downgraded = (!next.generation || next.generation.startsWith('macro-cache-'))
      && next.quotes.every(q => q.state !== 'LIVE');
    if (!downgraded && (next.asOfUtcMs ?? 0) < (snapshot.value?.asOfUtcMs ?? 0)) {
      error.value = '拒绝较旧的行情快照，保留上次展示。';
      return;
    }
    snapshot.value = next;
    now.value = receivedOnBrowser.value = Date.now();
    error.value = '';
  } catch (e) {
    if (request !== current || disposed || (current.signal.aborted && !timeout)) return;
    const status = (e as { status?: number })?.status;
    if (status === 401 || status === 403) {
      snapshot.value = null;
      error.value = '无权读取关联行情，已清除上次快照。';
    } else {
      error.value = snapshot.value ? '关联行情读取失败，仅保留上次快照。' : '无法读取关联行情。';
    }
  } finally {
    window.clearTimeout(deadline);
    if (request === current) request = null;
  }
}, POLL_MS);

function onVisibility() {
  visible.value = document.visibilityState !== 'hidden';
  now.value = Date.now();
  if (!visible.value) {
    receivedOnBrowser.value = 0;
    request?.abort();
  } else {
    void runOnce();
  }
}

onMounted(() => {
  document.addEventListener('visibilitychange', onVisibility);
  ticker = window.setInterval(() => { now.value = Date.now(); }, 1_000);
});
onUnmounted(() => {
  disposed = true;
  request?.abort();
  document.removeEventListener('visibilitychange', onVisibility);
  if (ticker !== undefined) window.clearInterval(ticker);
});
</script>

<style scoped>
.gold-cross{min-width:0;max-width:100%;padding:10px 12px 12px;margin-bottom:8px;border:1px solid var(--border-hairline);border-radius:12px;background:var(--bg-card);color:var(--text-primary)}
.cross-header,.cross-heading,.cross-controls,.shadow-heading,.quote-head,.quote-prices{display:flex;align-items:center;gap:8px;min-width:0;flex-wrap:wrap}
.cross-header,.quote-head,.shadow-summary{justify-content:space-between}
.cross-header{margin-bottom:8px}
.cross-heading,.shadow-heading{font-size:13px}
.cross-muted,.quote-status,.cross-notice{font-size:11px;color:var(--text-tertiary);overflow-wrap:anywhere}
.cross-notice{color:var(--text-secondary);margin:0 0 8px}
.ingress-summary{margin:0 0 6px;min-width:0}
.cross-select{max-width:100%;font-size:12px;color:var(--text-primary);background:var(--bg-card);border:1px solid var(--border-hairline);border-radius:6px;padding:4px 6px}
.quote-grid,.shadow-grid{list-style:none;padding:0;margin:0;display:grid;gap:6px;min-width:0;grid-template-columns:repeat(5,minmax(0,1fr))}
.quote-tile,.shadow-row{padding:6px 8px;min-width:0;border:1px solid var(--border-hairline);border-radius:7px;overflow-wrap:anywhere}
.quote-summary,.shadow-summary{cursor:pointer;list-style:none}
.quote-summary::-webkit-details-marker,.shadow-summary::-webkit-details-marker{display:none}
.quote-title{font-weight:600;font-size:12px}
.quote-live,.quote-up{color:var(--apple-green)}
.quote-down{color:var(--apple-red)}
.quote-value{font-size:13px;font-weight:600}
.quote-move{font-size:12px}
.quote-time{margin-top:2px}
.quote-details{display:grid;grid-template-columns:auto minmax(0,1fr);gap:3px 6px;margin:7px 0 0;font-size:11px}
.quote-details dt{color:var(--text-tertiary)}.quote-details dd{margin:0}
.shadow-area{padding-top:8px}.shadow-grid{grid-template-columns:repeat(3,minmax(0,1fr));margin-top:5px}
.shadow-summary{display:flex;flex-wrap:wrap;align-items:center;gap:4px;font-size:12px}
.shadow-state{color:var(--text-secondary)}
.shadow-detail p{margin:4px 0}.shadow-detail ul{padding-inline-start:13px}
.sr-only{position:absolute;width:1px;height:1px;padding:0;margin:-1px;overflow:hidden;clip:rect(0,0,0,0);white-space:nowrap;border:0}
@media(max-width:850px){.quote-grid{grid-template-columns:repeat(3,minmax(0,1fr))}}
@media(max-width:550px){.gold-cross{padding:8px}.quote-grid{grid-template-columns:repeat(2,minmax(0,1fr))}.cross-header{gap:6px}.shadow-heading{gap:4px}}
</style>
