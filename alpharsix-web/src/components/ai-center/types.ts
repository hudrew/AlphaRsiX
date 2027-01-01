export interface AiModelProfile {
  id: string;
  name: string;
  protocol: string;
  vendor: string;
  enabled: boolean;
  modelName: string;
  baseUrl: string;
  baseUrlEnv: string;
  apiKeyEnv: string;
  temperature: number;
  topP?: number | null;
  maxTokens: number;
  timeoutMs: number;
  maxRetries: number;
  responseFormat: string;
  notes: string;
}

export interface AiModelStatus {
  id: string;
  name?: string;
  modelName?: string;
  credentialReady?: boolean;
  apiKeySource?: string;
  maskedApiKey?: string;
  resolvedBaseUrl?: string;
}

export interface AiVendorPreset {
  vendor: string;
  label: string;
  protocol: string;
  defaultBaseUrl: string;
  defaultBaseUrlEnv?: string;
  defaultApiKeyEnv?: string;
  defaultResponseFormat?: string;
  suggestedModels?: string[];
  description?: string;
}

export interface AiTaskRoutes {
  alpharsixReviewModelId: string;
  newsImpactModelId: string;
  sessionBriefingModelId: string;
  mt5BacktestReviewModelId: string;
}

export interface AiConfig {
  mode: string;
  activeModelId: string;
  fallbackModelId: string;
  timeoutMs: number;
  promptVersion: string;
  grayZoneConfidenceMin: number;
  grayZoneConfidenceMax: number;
  allowGrayZoneVeto: boolean;
  triggerOnMacroConflict: boolean;
  triggerOnHighTimeframeClose: string[];
  taskRoutes: AiTaskRoutes;
  models: AiModelProfile[];
}

export interface AiTestResult {
  ok: boolean;
  latencyMs?: number;
  endpoint?: string;
  structuredOutputOk?: boolean;
  replyPreview?: string;
  errorMessage?: string;
}

export interface AiConfigResponse {
  config: AiConfig;
  rawYaml?: string;
  presets?: AiVendorPreset[];
  modelStatuses?: AiModelStatus[];
  activeModelSummary?: AiModelStatus | null;
  cachePath?: string;
  cacheEntries?: number;
  cacheSizeBytes?: number;
  secretFilePath?: string;
  secretFileExists?: boolean;
  dashscopeKeyConfigured?: boolean;
  openaiKeyConfigured?: boolean;
}

export interface AiAuditRow {
  utcTimestampMs: number;
  symbol: string;
  timeframe: string;
  aiAlpharsix: string;
  aiDirection: string;
  aiConfidence: number;
  vetoRecommended?: boolean;
  agreeWithQuant?: boolean;
  keyPatterns?: string[];
  reasoningSummary?: string;
  model?: string;
  provider?: string;
  fromCache?: boolean;
  latencyMs?: number;
}

export interface AiAttributionStats {
  trueVetoCount: number;
  falseVetoCount: number;
  vetoPrecision: number;
  vetoCount: number;
  agreeAccuracy: number;
  evaluatedAssessments: number;
  totalAssessments: number;
  cacheHitRate: number;
  avgLatencyMs: number;
  p95LatencyMs: number;
  estimatedTokensUsed?: number;
}

export interface RagArchetype {
  id: string;
  source: string;
  labelCn: string;
  dominantOutcome: string;
  continuationWinRate: number;
  reversionWinRate: number;
  sampleCount?: number;
}

export interface RagState {
  totalCount: number;
  empiricalCount: number;
  builtCount?: number;
  archetypes: RagArchetype[];
}
