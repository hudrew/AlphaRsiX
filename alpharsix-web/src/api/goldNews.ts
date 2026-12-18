import { apiRequest } from '@/api/client';

export const NEWS_KINDS = [
  { value: 'FED_RSS', label: '美联储官方 RSS' },
  { value: 'BLS_RSS', label: '美国劳工统计局官方 RSS' },
  { value: 'CN_NBS_RSS', label: '国家统计局 RSS' },
  { value: 'RSS', label: '公共 RSS（须获准）' },
  { value: 'X', label: 'X 博主' },
  { value: 'TELEGRAM', label: 'Telegram 群／频道' },
  { value: 'JIN10', label: '金十快讯' },
  { value: 'PAID', label: '机构付费源' },
  { value: 'LINK', label: '仅原站入口' },
  { value: 'POLYMARKET', label: 'Polymarket 黄金预测市场（只读）' },
  { value: 'KALSHI', label: 'Kalshi 黄金事件合约（只读）' },
  { value: 'PREDICTION_LINK', label: '预测参考（仅原站入口）' },
] as const;
export type NewsKind = typeof NEWS_KINDS[number]['value'];
export type NewsGroup = 'official' | 'media' | 'social';

export type NewsItem = {
  id: string;
  sourceId: string;
  sourceName: string;
  kind: NewsKind;
  title: string;
  url?: string | null;
  publishedAt?: string | number | null;
  receivedAt?: string | number | null;
  category?: string | null;
  language?: string | null;
};
export type NewsSourceInput = {
  name: string;
  kind: NewsKind;
  endpoint: string;
  account: string;
  enabled: boolean;
  intervalSeconds: number;
  includeKeywords: string[];
  excludeKeywords: string[];
  dailyLimit: number | null;
  monthlyLimit: number | null;
  version: number;
  credentialRef: string;
  authorizationRef: string;
  retentionDays: number;
};
export type NewsSource = NewsSourceInput & {
  id: string;
  credentialConfigured: boolean;
  status: string;
  lastSuccessAt?: string | number | null;
  detail?: string | null;
};
export type NewsFeedStatus = {
  sourceId: string;
  sourceName: string;
  kind: NewsKind;
  status: string;
  lastSuccessAt?: string | number | null;
};
export type NewsOriginalLink = { id: string; name: string; kind: NewsKind; url: string };
export type GoldPrediction = {
  id: string;
  sourceId: string;
  sourceName: string;
  title: string;
  url?: string | null;
  receivedAt?: string | number | null;
  kind?: 'POLYMARKET' | 'KALSHI';
  market: {
    up: number | null;
    down: number | null;
    deadline?: string | number | null;
    updatedAt?: string | number | null;
    state: string;
    quoteState?: 'FRESH' | 'STALE' | 'UNAVAILABLE' | null;
    labelA?: string | null;
    labelB?: string | null;
    quoteType?: string | null;
  };
};
export function marketPrice(value: number | null | undefined): string {
  return typeof value === 'number' && Number.isFinite(value) && value >= 0 && value <= 1
    ? (100 * value).toFixed(1) + '¢' : '未知';
}
export function marketOutcomeLabels(prediction: GoldPrediction): [string, string] | null {
  const { labelA, labelB, quoteType } = prediction.market;
  const a = labelA?.toUpperCase();
  const b = labelB?.toUpperCase();
  if (prediction.kind === 'KALSHI' && quoteType === 'BID_ASK_MIDPOINT') {
    if (a === 'YES' && b === 'NO') return ['是', '否'];
    if (a === 'NO' && b === 'YES') return ['否', '是'];
  } else if (prediction.kind === 'POLYMARKET' && quoteType === 'OUTCOME_PRICE') {
    if (a === 'UP' && b === 'DOWN') return ['涨', '跌'];
    if (a === 'DOWN' && b === 'UP') return ['跌', '涨'];
  }
  return null;
}
export const visibleMarketLabels = (prediction: GoldPrediction) =>
  prediction.market.state === 'OPEN' && prediction.market.quoteState === 'FRESH'
    ? marketOutcomeLabels(prediction) : null;

export type NewsAction = { status: string; detail?: string | null };
export type NewsQuery = {
  q?: string;
  sourceId?: string;
  category?: 'OFFICIAL' | 'SOCIAL' | 'NEWS';
  language?: string;
  after?: string;
  before?: string;
  limit?: number;
  cursor?: string;
};
export type NewsFilters = { group: '' | NewsGroup; source: string; language: string; range: number; keywords: string };
export function queryForNews(filters: NewsFilters, now = Date.now()): NewsQuery {
  const category = { official: 'OFFICIAL', social: 'SOCIAL', media: 'NEWS' } as const;
  return {
    q: filters.keywords.trim(),
    sourceId: filters.source,
    category: filters.group ? category[filters.group] : undefined,
    language: filters.language,
    after: filters.range ? new Date(now - filters.range * 86_400_000).toISOString() : undefined,
    before: filters.range ? new Date(now).toISOString() : undefined,
    limit: 50,
  };
}
export const getNewsItems = (signal?: AbortSignal, query: NewsQuery = {}) => {
  const params = new URLSearchParams({ limit: String(query.limit ?? 50) });
  for (const key of ['q', 'sourceId', 'category', 'language', 'after', 'before', 'cursor'] as const) {
    const value = query[key];
    if (value) params.set(key, value);
  }
  return apiRequest<{ items: NewsItem[]; links?: NewsOriginalLink[]; predictions?: GoldPrediction[]; statuses?: NewsFeedStatus[]; nextCursor?: string | null }>(
    '/news/items?' + params.toString(), 'GET', undefined, undefined, signal,
  );
};
export const getNewsSources = (signal?: AbortSignal) =>
  apiRequest<{ sources: NewsSource[] }>('/news/sources', 'GET', undefined, undefined, signal);
export const saveNewsSource = (id: string, input: NewsSourceInput) =>
  apiRequest<NewsSource>('/news/sources/' + encodeURIComponent(id), 'PUT', input);
export const deleteNewsSource = (id: string, version: number) =>
  apiRequest('/news/sources/' + encodeURIComponent(id) + '?version=' + encodeURIComponent(version), 'DELETE');
export const checkNewsSource = (id: string, action: 'test' | 'sync') =>
  apiRequest<NewsAction>('/news/sources/' + encodeURIComponent(id) + '/' + action, 'POST');

export function newsGroup(item: Pick<NewsItem, 'kind' | 'category'>): NewsGroup {
  if (item.kind === 'X' || item.kind === 'TELEGRAM' || item.category === 'SOCIAL') return 'social';
  if (item.category === 'OFFICIAL' || item.kind === 'FED_RSS' || item.kind === 'BLS_RSS' || item.kind === 'CN_NBS_RSS') return 'official';
  return 'media';
}

export function safeNewsUrl(raw?: string | null): string | undefined {
  if (!raw) return;
  try {
    const url = new URL(raw);
    if (url.protocol === 'https:' && !url.username && !url.password) return url.href;
  } catch { /* An invalid upstream link is not actionable. */ }
}
