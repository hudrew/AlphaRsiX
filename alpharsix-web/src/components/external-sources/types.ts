import type { DataSourcesState, NotificationPersistenceInfo } from '@/types/alpharsix';

export { getErrorMessage } from '@/utils/diagnostics';

export interface SourceHealthInfo {
  status?: string;
  latencyMs?: number | null;
  message?: string;
  checkedAtUtcMs?: number;
  [key: string]: unknown;
}

export interface MacroSourceItem {
  id: string;
  name: string;
  type: string;
  enabled: boolean;
  active?: boolean;
  priority: number;
  baseUrl: string;
  apiKeyConfigured?: boolean;
  maskedApiKey?: string;
  timeoutSec: number;
  proxyPolicy?: string;
  description?: string;
  factorSymbolOverrides?: Record<string, string>;
  health?: SourceHealthInfo | null;
  [key: string]: unknown;
}

export interface CalendarSourceItem {
  id: string;
  name: string;
  type: string;
  enabled: boolean;
  active?: boolean;
  priority: number;
  urls: string[];
  apiKeyConfigured?: boolean;
  maskedApiKey?: string;
  timeoutSec: number;
  proxyPolicy?: string;
  description?: string;
  health?: SourceHealthInfo | null;
  [key: string]: unknown;
}

export interface WebhookChannelItem {
  id: string;
  name: string;
  provider: string;
  enabled: boolean;
  url?: string;
  urlEnv?: string;
  secretConfigured?: boolean;
  maskedSecret?: string;
  notifyAlerts?: boolean;
  notifyBriefings?: boolean;
  notifyFailover?: boolean;
  description?: string;
  health?: SourceHealthInfo | null;
  [key: string]: unknown;
}

export interface ProxyPoolNodeStatus {
  url: string;
  healthy: boolean;
  active: boolean;
  lastLatencyMs?: number | null;
  message?: string;
  [key: string]: unknown;
}

export interface ProxyLastTestResult {
  ok: boolean;
  latencyMs?: number | null;
  message?: string;
  checkedAtUtcMs?: number;
  [key: string]: unknown;
}

export interface ProxyOverview {
  mode?: string;
  proxyUrl?: string;
  effectiveProxyUrl?: string;
  envHttpProxy?: string;
  proxyPool?: string[];
  autoFailoverProxy?: boolean;
  fallbackDirectOnProxyFailure?: boolean;
  noProxyHosts?: string[];
  connectTimeoutSec?: number;
  testUrl?: string;
  poolStatus?: ProxyPoolNodeStatus[];
  lastTest?: ProxyLastTestResult | null;
  [key: string]: unknown;
}

export interface ProxyFormState {
  mode: string;
  proxyUrl: string;
  proxyPoolText: string;
  autoFailoverProxy: boolean;
  fallbackDirectOnProxyFailure: boolean;
  noProxyText: string;
  connectTimeoutSec: number;
  testUrl: string;
}

export interface MacroFormState {
  id: string;
  name: string;
  type: string;
  enabled: boolean;
  priority: number;
  baseUrl: string;
  apiKey: string;
  timeoutSec: number;
  proxyPolicy: string;
  description: string;
  overridesText: string;
}

export interface CalendarFormState {
  id: string;
  name: string;
  type: string;
  enabled: boolean;
  priority: number;
  urlsText: string;
  apiKey: string;
  timeoutSec: number;
  proxyPolicy: string;
  description: string;
}

export interface WebhookFormState {
  id: string;
  name: string;
  provider: string;
  enabled: boolean;
  url: string;
  urlEnv: string;
  secret: string;
  notifyAlerts: boolean;
  notifyBriefings: boolean;
  notifyFailover: boolean;
  description: string;
}

export interface FailoverLogEntry {
  timestampUtcMs: number;
  domain: string;
  fromSourceId: string;
  toSourceId: string;
  mode?: string;
  reason?: string;
  [key: string]: unknown;
}

export interface DomainHealthCheckSummary {
  healthyCount?: number;
  checkedCount?: number;
  autoSwitched?: boolean;
  activeSourceId?: string;
  switchOutcome?: {
    activeSourceName?: string;
    [key: string]: unknown;
  };
  [key: string]: unknown;
}

export interface FullHealthCheckResult {
  checkedAtUtcMs?: number;
  elapsedMs?: number;
  kline?: DomainHealthCheckSummary;
  macro?: DomainHealthCheckSummary;
  calendar?: DomainHealthCheckSummary;
  proxy?: {
    ok?: boolean;
    latencyMs?: number;
    message?: string;
  };
  ai?: {
    ok?: boolean;
    message?: string;
  };
  overview?: ExternalSourcesOverview;
  [key: string]: unknown;
}

export interface ExternalSourcesOverview {
  kline?: DataSourcesState | null;
  macro?: {
    autoSwitchEnabled?: boolean;
    cacheTtlSec?: number;
    sources?: MacroSourceItem[];
    [key: string]: unknown;
  } | null;
  calendar?: {
    autoSwitchEnabled?: boolean;
    fallbackToSeedOnFailure?: boolean;
    sources?: CalendarSourceItem[];
    [key: string]: unknown;
  } | null;
  ai?: {
    mode?: string;
    activeModelId?: string;
    models?: unknown[];
    [key: string]: unknown;
  } | null;
  webhooks?: {
    notifyOnDataSourceFailover?: boolean;
    channels?: WebhookChannelItem[];
    [key: string]: unknown;
  } | null;
  notificationPersistence?: NotificationPersistenceInfo | null;
  proxy?: ProxyOverview | null;
  failoverLog?: FailoverLogEntry[];
  lastFullCheck?: FullHealthCheckResult | null;
  [key: string]: unknown;
}

export interface ProbeResponse {
  ok?: boolean;
  name?: string;
  message?: string;
  latencyMs?: number;
  sourceName?: string;
  sourceId?: string;
  effectiveProxy?: string;
  synced?: boolean;
  provider?: string;
  fetchedCount?: number;
  [key: string]: unknown;
}
