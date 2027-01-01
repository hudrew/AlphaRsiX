import type { ParamBoundSpec } from '@/types/alphaRsi';

export type ParamCategory =
  | 'signal'
  | 'filter'
  | 'exit'
  | 'risk'
  | 'session'
  | 'system'
  | 'general';

export const PARAM_CATEGORY_META: Record<ParamCategory, { label: string; tone: 'primary' | 'success' | 'warning' | 'danger' | 'info' }> = {
  signal: { label: '信号周期', tone: 'primary' },
  filter: { label: '入场过滤', tone: 'success' },
  exit: { label: '止盈止损', tone: 'warning' },
  risk: { label: '仓位风控', tone: 'danger' },
  session: { label: '时段控制', tone: 'primary' },
  system: { label: '系统标识', tone: 'info' },
  general: { label: '通用参数', tone: 'info' }
};

export interface ParamBoundRow {
  key: string;
  baseValue: string;
  enabled: boolean;
  min: number;
  max: number;
  step: number;
  integer: boolean;
  category?: ParamCategory;
  categoryLabel?: string;
  description?: string;
  group?: string;
  dataType?: 'int' | 'double' | 'bool' | 'enum' | 'string';
  recommended?: boolean;
  source?: 'set' | 'mq5' | 'merged' | 'saved';
}

export interface ParsedMq5Input {
  key: string;
  rawType: string;
  dataType: 'int' | 'double' | 'bool' | 'enum' | 'string';
  defaultValue: string;
  numericValue: number | null;
  group: string;
  description: string;
  category: ParamCategory;
  recommended: boolean;
}

export interface SearchSpaceSummary {
  selectedCount: number;
  estimatedCombinations: number;
  riskLevel: 'ok' | 'warn' | 'high';
  message: string;
}

function roundClean(v: number): number {
  return Math.round(v * 10000) / 10000;
}

function toFiniteNumber(raw: unknown): number | null {
  if (typeof raw === 'number') return Number.isFinite(raw) ? raw : null;
  if (typeof raw === 'string') {
    const trimmed = raw.trim();
    if (!trimmed) return null;
    const n = Number(trimmed);
    return Number.isFinite(n) ? n : null;
  }
  return null;
}

/**
 * Semantically classifies an EA input parameter by its identifier, MQL5 group, and comment.
 * Marks operational/system identifiers (MagicNumber, Comment, Debug, Logs, UI panels) as
 * non-recommended for evolutionary optimization to prevent wasted trials.
 */
export function classifyEaParam(
  key: string,
  description = '',
  group = ''
): { category: ParamCategory; categoryLabel: string; recommended: boolean } {
  const haystack = `${key} ${description} ${group}`.toLowerCase();
  const keyLower = key.toLowerCase();

  if (
    /(magic|comment|prefix|suffix|debug|verbose|log_|logfile|print|panel|dashboard|chart|alert|email|push|notify|webhook|token|url|file|path|version|showui|display)/.test(
      keyLower
    ) ||
    /(魔术号|注释|调试|日志|面板|提醒|推送|文件路径|系统标识)/.test(haystack)
  ) {
    return {
      category: 'system',
      categoryLabel: PARAM_CATEGORY_META.system.label,
      recommended: false
    };
  }

  if (
    /(sl|tp|stoploss|takeprofit|trail|breakeven|be_|exit|close|hold|maxbar|timeout|partial)/.test(keyLower) ||
    /(止损|止盈|保本|移动止损|平仓|出场|持仓)/.test(haystack)
  ) {
    return {
      category: 'exit',
      categoryLabel: PARAM_CATEGORY_META.exit.label,
      recommended: true
    };
  }

  if (
    /(lot|risk|margin|equity|drawdown|dd_|maxpos|maxorder|maxtrade|daily|losslimit|balance|volume)/.test(keyLower) ||
    /(手数|仓位|风控|回撤|日亏|最大持仓|资金)/.test(haystack)
  ) {
    return {
      category: 'risk',
      categoryLabel: PARAM_CATEGORY_META.risk.label,
      recommended: true
    };
  }

  if (
    /(spread|atr|vol|chop|adx|filter|thresh|ratio|slippage|news|event|regime|range|zscore|dist)/.test(keyLower) ||
    /(点差|波动|过滤|阈值|滑点|新闻|事件|震荡|比率)/.test(haystack)
  ) {
    return {
      category: 'filter',
      categoryLabel: PARAM_CATEGORY_META.filter.label,
      recommended: true
    };
  }

  if (
    /(hour|minute|session|start|end|london|ny_|asia|weekday|friday|monday|time|window)/.test(keyLower) ||
    /(时段|开盘|收盘|小时|星期|交易时间)/.test(haystack)
  ) {
    return {
      category: 'session',
      categoryLabel: PARAM_CATEGORY_META.session.label,
      recommended: true
    };
  }

  if (
    /(rsi|ema|sma|wma|ma_|macd|boll|bb_|period|len|lookback|bar|breakout|fast|slow|shift|signal|entry|tf|timeframe|momentum|keltner|cci|stoch)/.test(
      keyLower
    ) ||
    /(周期|均线|动量|突破|入场|信号|回看|指标)/.test(haystack)
  ) {
    return {
      category: 'signal',
      categoryLabel: PARAM_CATEGORY_META.signal.label,
      recommended: true
    };
  }

  return {
    category: 'general',
    categoryLabel: PARAM_CATEGORY_META.general.label,
    recommended: true
  };
}

function inferDefaultRange(baseNum: number, isInt: boolean): { min: number; max: number; step: number } {
  let minVal: number;
  let maxVal: number;
  if (Math.abs(baseNum) < 1e-9) {
    minVal = 0;
    maxVal = isInt ? 10 : 1;
  } else {
    const delta = Math.abs(baseNum) * 0.5;
    minVal = roundClean(baseNum >= 0 ? Math.max(0, baseNum - delta) : baseNum - delta);
    maxVal = roundClean(baseNum + delta);
    if (isInt) {
      minVal = Math.floor(minVal);
      maxVal = Math.max(minVal + 1, Math.ceil(maxVal));
    }
    if (maxVal <= minVal) {
      maxVal = roundClean(minVal + (isInt ? 1 : 0.1));
    }
  }
  const stepVal = isInt
    ? Math.max(1, Math.round((maxVal - minVal) / 10))
    : roundClean(Math.max(0.01, (maxVal - minVal) / 10));
  return { min: minVal, max: maxVal, step: stepVal };
}

function normalizeMq5Type(rawType: string): ParsedMq5Input['dataType'] {
  const t = rawType.trim().toLowerCase();
  if (t === 'bool') return 'bool';
  if (t === 'string') return 'string';
  if (t === 'double' || t === 'float') return 'double';
  if (/^(int|uint|long|ulong|short|ushort|char|uchar)$/.test(t)) return 'int';
  return 'enum';
}

/**
 * Extracts `input` / `sinput` parameter declarations, `input group` headers, and inline comments
 * from MQL5 (.mq5 / .mqh) source code so users can identify tunable EA parameters with descriptions.
 */
export function parseMq5InputParams(mq5Source: string): ParsedMq5Input[] {
  const results: ParsedMq5Input[] = [];
  const seen = new Set<string>();
  let currentGroup = '';

  for (const rawLine of (mq5Source || '').split(/\r?\n/)) {
    const line = rawLine.trim();
    if (!line || line.startsWith('//') || line.startsWith('#')) continue;

    // Match: input group "=== Entry Filters ==="
    const groupMatch = line.match(/^(?:s?input)\s+group\s+"([^"]*)"/i);
    if (groupMatch) {
      currentGroup = groupMatch[1].replace(/^[=\-\s]+|[=\-\s]+$/g, '').trim();
      continue;
    }

    // Match: input/sinput <type> <name> = <value>; // optional comment
    const declMatch = line.match(
      /^(?:s?input)\s+([A-Za-z_]\w*)\s+([A-Za-z_]\w*)\s*=\s*([^;]+);(?:\s*\/\/\s*(.*))?$/
    );
    if (!declMatch) continue;

    const [, rawType, key, rawVal, inlineComment] = declMatch;
    if (!key || seen.has(key)) continue;
    seen.add(key);

    const dataType = normalizeMq5Type(rawType);
    const defaultValue = rawVal.trim().replace(/^"(.*)"$/, '$1');
    const numericValue =
      dataType === 'int' || dataType === 'double' ? toFiniteNumber(defaultValue) : null;
    const description = (inlineComment || '').trim();
    const { category, recommended } = classifyEaParam(key, description, currentGroup);

    results.push({
      key,
      rawType,
      dataType,
      defaultValue,
      numericValue,
      group: currentGroup,
      description,
      category,
      recommended: recommended && (dataType === 'int' || dataType === 'double')
    });
  }

  return results;
}

/**
 * Parses MT5 .set content (`Key=Value` or `Key=Value||Start||Step||Stop||Y`)
 * and merges with existing `paramBounds` into editable L1 bound rows.
 */
export function parseSetToParamBoundRows(
  setContent: string,
  existingBounds?: Record<string, ParamBoundSpec | Record<string, unknown>>
): ParamBoundRow[] {
  const rows: ParamBoundRow[] = [];
  const seen = new Set<string>();
  const existing = existingBounds ?? {};

  for (const rawLine of (setContent || '').split(/\r?\n/)) {
    const line = rawLine.trim();
    if (!line || line.startsWith(';') || line.startsWith('#') || !line.includes('=')) {
      continue;
    }
    const eqIdx = line.indexOf('=');
    const key = line.slice(0, eqIdx).trim();
    const rhs = line.slice(eqIdx + 1).trim();
    if (!key || seen.has(key)) continue;

    const parts = rhs.split('||').map((p) => p.trim());
    const baseStr = parts[0] ?? '';
    const baseNum = toFiniteNumber(baseStr);
    if (baseNum === null) continue; // skip non-numeric string/boolean settings

    seen.add(key);
    const saved = existing[key] as Record<string, unknown> | undefined;
    const savedMin = saved ? toFiniteNumber(saved.min) : null;
    const savedMax = saved ? toFiniteNumber(saved.max) : null;
    const savedStep = saved ? toFiniteNumber(saved.step) : null;
    const savedDesc = typeof saved?.description === 'string' ? saved.description : '';
    const savedGroup = typeof saved?.group === 'string' ? saved.group : '';

    // MT5 .set optional optimization range: Value||Start||Step||Stop||Y
    const optStart = parts.length >= 4 ? toFiniteNumber(parts[1]) : null;
    const optStep = parts.length >= 4 ? toFiniteNumber(parts[2]) : null;
    const optStop = parts.length >= 4 ? toFiniteNumber(parts[3]) : null;
    const optEnabled = parts.length >= 5 && parts[4].toUpperCase() === 'Y';

    const isInt =
      typeof saved?.integer === 'boolean'
        ? saved.integer
        : Number.isInteger(baseNum) &&
          (optStep === null || Number.isInteger(optStep)) &&
          !baseStr.includes('.');

    let minVal: number;
    let maxVal: number;
    if (savedMin !== null && savedMax !== null && savedMax > savedMin) {
      minVal = savedMin;
      maxVal = savedMax;
    } else if (optStart !== null && optStop !== null && optStop > optStart) {
      minVal = optStart;
      maxVal = optStop;
    } else {
      const inferred = inferDefaultRange(baseNum, isInt);
      minVal = inferred.min;
      maxVal = inferred.max;
    }

    const defaultStep = isInt
      ? Math.max(1, Math.round((maxVal - minVal) / 10))
      : roundClean(Math.max(0.01, (maxVal - minVal) / 10));
    const stepVal =
      savedStep !== null && savedStep > 0
        ? savedStep
        : optStep !== null && optStep > 0
          ? optStep
          : defaultStep;

    const { category, categoryLabel, recommended } = classifyEaParam(key, savedDesc, savedGroup);

    rows.push({
      key,
      baseValue: baseStr,
      enabled: Boolean(saved) || optEnabled,
      min: minVal,
      max: maxVal,
      step: stepVal,
      integer: isInt,
      category,
      categoryLabel,
      description: savedDesc || undefined,
      group: savedGroup || undefined,
      dataType: isInt ? 'int' : 'double',
      recommended,
      source: 'set'
    });
  }

  // Keep any previously saved bounds whose keys are not in the current .set text
  for (const [key, rawSpec] of Object.entries(existing)) {
    if (seen.has(key) || !rawSpec || typeof rawSpec !== 'object') continue;
    const spec = rawSpec as Record<string, unknown>;
    const minVal = toFiniteNumber(spec.min);
    const maxVal = toFiniteNumber(spec.max);
    if (minVal === null || maxVal === null || maxVal <= minVal) continue;
    const isInt = Boolean(spec.integer);
    const stepVal = toFiniteNumber(spec.step) ?? (isInt ? 1 : roundClean((maxVal - minVal) / 10));
    const savedDesc = typeof spec.description === 'string' ? spec.description : '';
    const savedGroup = typeof spec.group === 'string' ? spec.group : '';
    const { category, categoryLabel, recommended } = classifyEaParam(key, savedDesc, savedGroup);
    rows.push({
      key,
      baseValue: '',
      enabled: true,
      min: minVal,
      max: maxVal,
      step: stepVal > 0 ? stepVal : isInt ? 1 : 0.05,
      integer: isInt,
      category,
      categoryLabel,
      description: savedDesc || undefined,
      group: savedGroup || undefined,
      dataType: isInt ? 'int' : 'double',
      recommended,
      source: 'saved'
    });
  }

  return rows;
}

/**
 * Dual-source EA parameter discovery: fuses MQL5 `.mq5`/`.mqh` input declarations
 * (descriptions, groups, types, defaults) with MT5 `.set` values/ranges and saved bounds.
 */
export function discoverEaParameters(options: {
  mq5Content?: string;
  setContent?: string;
  existingBounds?: Record<string, ParamBoundSpec | Record<string, unknown>>;
}): {
  rows: ParamBoundRow[];
  nonNumericInputs: ParsedMq5Input[];
} {
  const mq5Inputs = options.mq5Content ? parseMq5InputParams(options.mq5Content) : [];
  const mq5ByKey = new Map<string, ParsedMq5Input>();
  const nonNumericInputs: ParsedMq5Input[] = [];

  for (const item of mq5Inputs) {
    mq5ByKey.set(item.key, item);
    if (item.numericValue === null) {
      nonNumericInputs.push(item);
    }
  }

  const baseRows = parseSetToParamBoundRows(options.setContent || '', options.existingBounds);
  const mergedRows: ParamBoundRow[] = [];
  const seen = new Set<string>();

  for (const row of baseRows) {
    seen.add(row.key);
    const mq5 = mq5ByKey.get(row.key);
    if (mq5) {
      const { category, categoryLabel, recommended } = classifyEaParam(
        row.key,
        mq5.description || row.description || '',
        mq5.group || row.group || ''
      );
      mergedRows.push({
        ...row,
        baseValue: row.baseValue || mq5.defaultValue,
        integer: mq5.dataType === 'int' ? true : row.integer,
        category,
        categoryLabel,
        description: mq5.description || row.description,
        group: mq5.group || row.group,
        dataType: mq5.dataType,
        recommended,
        source: 'merged'
      });
    } else {
      mergedRows.push(row);
    }
  }

  // Append numeric parameters discovered only from .mq5 source
  for (const item of mq5Inputs) {
    if (seen.has(item.key) || item.numericValue === null) continue;
    const isInt = item.dataType === 'int';
    const inferred = inferDefaultRange(item.numericValue, isInt);
    mergedRows.push({
      key: item.key,
      baseValue: item.defaultValue,
      enabled: item.recommended,
      min: inferred.min,
      max: inferred.max,
      step: inferred.step,
      integer: isInt,
      category: item.category,
      categoryLabel: PARAM_CATEGORY_META[item.category].label,
      description: item.description || undefined,
      group: item.group || undefined,
      dataType: item.dataType,
      recommended: item.recommended,
      source: 'mq5'
    });
  }

  return { rows: mergedRows, nonNumericInputs };
}

/**
 * Estimates discrete search space cardinality and overfitting dimension risk
 * for the selected EA parameter subset.
 */
export function estimateSearchSpace(rows: ParamBoundRow[], maxRecommendedDims = 5): SearchSpaceSummary {
  const enabled = rows.filter((r) => r.enabled);
  const selectedCount = enabled.length;
  if (selectedCount === 0) {
    return {
      selectedCount: 0,
      estimatedCombinations: 0,
      riskLevel: 'warn',
      message: '尚未勾选任何研究参数，请至少勾选 1 项可调 EA 参数'
    };
  }

  let combinations = 1;
  for (const row of enabled) {
    const step = row.step > 0 ? row.step : row.integer ? 1 : 0.1;
    const span = Math.max(0, row.max - row.min);
    const points = Math.max(2, Math.floor(span / step) + 1);
    combinations = Math.min(10_000_000, combinations * points);
  }

  if (selectedCount > maxRecommendedDims || combinations > 100_000) {
    return {
      selectedCount,
      estimatedCombinations: combinations,
      riskLevel: 'high',
      message: `已选 ${selectedCount} 维（约 ${combinations.toLocaleString()} 组网格点），超过防过拟合建议上限（≤${maxRecommendedDims} 维），建议聚焦核心参数子集`
    };
  }

  if (selectedCount >= 4 || combinations > 10_000) {
    return {
      selectedCount,
      estimatedCombinations: combinations,
      riskLevel: 'warn',
      message: `已选 ${selectedCount} 维（约 ${combinations.toLocaleString()} 组网格点），建议先粗步长探索高原再精细收窄`
    };
  }

  return {
    selectedCount,
    estimatedCombinations: combinations,
    riskLevel: 'ok',
    message: `已选 ${selectedCount} 维（约 ${combinations.toLocaleString()} 组网格点），维度适中，符合低维高原寻优规范`
  };
}

/**
 * Validates and converts enabled rows into the backend `paramBounds` payload.
 */
export function serializeParamBoundRows(rows: ParamBoundRow[]): {
  bounds: Record<string, ParamBoundSpec>;
  error: string | null;
} {
  const bounds: Record<string, ParamBoundSpec> = {};
  for (const row of rows) {
    if (!row.enabled) continue;
    const key = row.key.trim();
    if (!key) {
      return { bounds: {}, error: '存在已启用但参数名为空的行' };
    }
    if (!Number.isFinite(row.min) || !Number.isFinite(row.max) || row.max <= row.min) {
      return { bounds: {}, error: `参数 ${key} 边界非法：必须满足 Min < Max` };
    }
    if (!Number.isFinite(row.step) || row.step <= 0) {
      return { bounds: {}, error: `参数 ${key} 步长非法：必须大于 0` };
    }
    const spec: ParamBoundSpec = {
      min: row.min,
      max: row.max,
      step: row.step,
      integer: row.integer
    };
    if (row.description) spec.description = row.description;
    if (row.group) spec.group = row.group;
    bounds[key] = spec;
  }
  return { bounds, error: null };
}
