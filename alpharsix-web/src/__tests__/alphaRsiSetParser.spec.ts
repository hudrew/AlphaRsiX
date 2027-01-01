import { describe, expect, it } from 'vitest';
import {
  classifyEaParam,
  discoverEaParameters,
  estimateSearchSpace,
  parseMq5InputParams,
  parseSetToParamBoundRows,
  serializeParamBoundRows
} from '@/utils/alphaRsiSetParser';

describe('alphaRsiSetParser', () => {
  it('parses MT5 .set numeric parameters and optimization ranges while skipping comments and strings', () => {
    const setText = [
      '; MT5 strategy inputs',
      'InpComment=GoldBreakout',
      'InpMaxSpreadAtrRatio=0.35||0.15||0.05||0.50||Y',
      'InpBreakoutBars=12||6||2||24||N',
      'InpMinAtrPips=8.5'
    ].join('\n');

    const rows = parseSetToParamBoundRows(setText);
    expect(rows.map((r) => r.key)).toEqual(['InpMaxSpreadAtrRatio', 'InpBreakoutBars', 'InpMinAtrPips']);

    expect(rows[0]).toMatchObject({
      key: 'InpMaxSpreadAtrRatio',
      enabled: true,
      min: 0.15,
      max: 0.5,
      step: 0.05,
      integer: false
    });
    expect(rows[1]).toMatchObject({
      key: 'InpBreakoutBars',
      enabled: false,
      min: 6,
      max: 24,
      step: 2,
      integer: true
    });
    expect(rows[2].min).toBeLessThan(rows[2].max);
    expect(rows[2].step).toBeGreaterThan(0);
  });

  it('preserves saved paramBounds and rejects invalid bounds on serialization', () => {
    const rows = parseSetToParamBoundRows('InpAtrMult=1.5\n', {
      InpAtrMult: { min: 1.0, max: 3.0, step: 0.25, integer: false },
      InpExtraSaved: { min: 2, max: 10, step: 1, integer: true }
    });
    expect(rows).toHaveLength(2);
    expect(rows[0].enabled).toBe(true);
    expect(rows[1].key).toBe('InpExtraSaved');

    const ok = serializeParamBoundRows(rows);
    expect(ok.error).toBeNull();
    expect(ok.bounds.InpAtrMult).toEqual({ min: 1.0, max: 3.0, step: 0.25, integer: false });

    const bad = serializeParamBoundRows([
      { key: 'InpBad', baseValue: '10', enabled: true, min: 10, max: 5, step: 1, integer: true }
    ]);
    expect(bad.error).toContain('Min < Max');
  });

  it('parses MQL5 input groups, types, inline comments, and classifies system params as non-recommended', () => {
    const mq5 = [
      'input group "=== 信号参数 ==="',
      'input int InpRsiPeriod = 14; // RSI 周期',
      'input double InpStopLossAtr = 1.5; // 止损 ATR 倍数',
      'input double InpTrailingStop = 2.0; // 移动止盈',
      'input group "=== 系统标识 ==="',
      'input long InpMagicNumber = 202601; // 魔术号',
      'input string InpOrderComment = "AlphaRsi"; // 订单备注',
      'input bool InpDebugLog = false; // 调试日志'
    ].join('\n');

    const inputs = parseMq5InputParams(mq5);
    expect(inputs).toHaveLength(6);

    const rsi = inputs.find((i) => i.key === 'InpRsiPeriod');
    expect(rsi).toMatchObject({
      group: '信号参数',
      dataType: 'int',
      numericValue: 14,
      description: 'RSI 周期',
      category: 'signal',
      recommended: true
    });

    const magic = inputs.find((i) => i.key === 'InpMagicNumber');
    expect(magic).toMatchObject({
      group: '系统标识',
      category: 'system',
      recommended: false
    });

    expect(classifyEaParam('InpRiskPct')).toMatchObject({ category: 'risk', recommended: true });
    expect(classifyEaParam('InpStopLossAtr')).toMatchObject({ category: 'exit', recommended: true });
    expect(classifyEaParam('InpTakeProfitPips')).toMatchObject({ category: 'exit', recommended: true });
    expect(classifyEaParam('InpMaxSpreadPips')).toMatchObject({ category: 'filter', recommended: true });
    expect(classifyEaParam('InpDebugPanel')).toMatchObject({ category: 'system', recommended: false });
  });

  it('fuses .mq5 + .set + existingBounds and estimates search-space overfitting risk', () => {
    const mq5 = [
      'input group "Entry"',
      'input int InpRsiPeriod = 14; // RSI 周期',
      'input double InpStopLossAtr = 1.5; // 止损倍数',
      'input long InpMagicNumber = 1001; // 魔术号',
      'input string InpComment = "Demo"; // 注释'
    ].join('\n');
    const setText = [
      'InpRsiPeriod=14||8||2||24||Y',
      'InpStopLossAtr=1.5||1.0||0.25||2.5||Y',
      'InpMagicNumber=1001'
    ].join('\n');

    const { rows, nonNumericInputs } = discoverEaParameters({ mq5Content: mq5, setContent: setText });
    expect(nonNumericInputs.map((n) => n.key)).toEqual(['InpComment']);

    const rsiRow = rows.find((r) => r.key === 'InpRsiPeriod')!;
    expect(rsiRow).toMatchObject({
      enabled: true,
      min: 8,
      max: 24,
      step: 2,
      description: 'RSI 周期',
      group: 'Entry',
      source: 'merged'
    });

    const magicRow = rows.find((r) => r.key === 'InpMagicNumber')!;
    expect(magicRow.category).toBe('system');
    expect(magicRow.enabled).toBe(false);

    const lowDim = estimateSearchSpace(rows);
    expect(lowDim.selectedCount).toBe(2);
    expect(lowDim.riskLevel).toBe('ok');

    const highDimRows = Array.from({ length: 6 }, (_, i) => ({
      key: `P${i}`,
      baseValue: '10',
      enabled: true,
      min: 1,
      max: 20,
      step: 1,
      integer: true
    }));
    const highRisk = estimateSearchSpace(highDimRows);
    expect(highRisk.riskLevel).toBe('high');
  });
});
