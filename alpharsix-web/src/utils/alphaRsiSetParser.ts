import type { ParamBoundSpec } from '@/types/alphaRsi';

export interface ParamBoundRow {
  key: string;
  baseValue: string;
  enabled: boolean;
  min: number;
  max: number;
  step: number;
  integer: boolean;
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
    } else if (Math.abs(baseNum) < 1e-9) {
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

    const defaultStep = isInt
      ? Math.max(1, Math.round((maxVal - minVal) / 10))
      : roundClean(Math.max(0.01, (maxVal - minVal) / 10));
    const stepVal =
      savedStep !== null && savedStep > 0
        ? savedStep
        : optStep !== null && optStep > 0
          ? optStep
          : defaultStep;

    rows.push({
      key,
      baseValue: baseStr,
      enabled: Boolean(saved) || optEnabled,
      min: minVal,
      max: maxVal,
      step: stepVal,
      integer: isInt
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
    rows.push({
      key,
      baseValue: '',
      enabled: true,
      min: minVal,
      max: maxVal,
      step: stepVal > 0 ? stepVal : isInt ? 1 : 0.05,
      integer: isInt
    });
  }

  return rows;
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
    bounds[key] = {
      min: row.min,
      max: row.max,
      step: row.step,
      integer: row.integer
    };
  }
  return { bounds, error: null };
}
