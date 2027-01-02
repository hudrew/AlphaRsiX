import { formatBjt } from '@/api/client';
import type { ChartPalette } from '@/styles/chartTheme';
import { assessmentMarkerAnchor } from '@/utils/assessmentMarker';
import { drawingSegments, type ChartDrawing } from '@/utils/chartDrawings';
import { appendKeyLevelsOverlay, type KeyLevelsSnapshotDto } from '@/components/chart/keyLevelsOverlay';
import { buildCapitalBombSeries, buildOrderFlowSubSeries } from '@/components/chart/orderFlowLayer';
import type { PriceActionKind } from '@/components/chart/priceAction';
import { escapeChartNoteText } from '@/composables/useChartNotes';
import type { OverlayKey, SubMode } from '@/config/chartIndicators';

const MONO_FONT = '"SF Mono", ui-monospace, SFMono-Regular, Menlo, Consolas, monospace';

const STUDY_LABELS: Record<PriceActionKind, string> = {
  PIN_BAR: 'Pin Bar',
  HARAMI: '孕线',
  INSIDE_BAR: '内包线',
  ENGULFING: '吞没',
  STRUCTURE_BREAK: '结构突破',
  SWEEP_RECLAIM: '扫回',
  BREAKOUT_RETEST: '突破回踩',
  RSI_DIVERGENCE: 'RSI 背离',
  MACD_DIVERGENCE: 'MACD 背离',
  VOLUME_PROXY_DIVERGENCE: '相对量代理背离'
};

export interface ChartBarPoint {
  t: number;
  ct?: number;
  o: number;
  h: number;
  l: number;
  c: number;
  vol?: number | null;
  alpharsix?: string;
  dir?: string;
  ema9?: number | null;
  ema21?: number | null;
  ema55?: number | null;
  ema200?: number | null;
  bollUp?: number | null;
  bollMid?: number | null;
  bollLow?: number | null;
  vwap?: number | null;
  macd?: number | null;
  macdSig?: number | null;
  macdHist?: number | null;
  rsi?: number | null;
  kdjK?: number | null;
  kdjD?: number | null;
  kdjJ?: number | null;
  atr14?: number | null;
  atrRatio?: number | null;
  er?: number | null;
  adx?: number | null;
  chop?: number | null;
  [key: string]: unknown;
}

export interface ChartAiAssessment {
  utcTimestampMs: number;
  vetoRecommended?: boolean;
  [key: string]: unknown;
}

export interface ChartPayloadLike {
  aiAssessments?: ChartAiAssessment[];
  [key: string]: unknown;
}

export interface ChartVpBin {
  low: number;
  high: number;
  buy?: number;
  sell?: number;
  total?: number;
}

export interface ChartVpData {
  pocPrice?: number;
  bins?: ChartVpBin[];
  [key: string]: unknown;
}

export interface ChartNoteItem {
  barUtcMs?: number;
  price?: number;
  tag?: string;
  content?: string;
  [key: string]: unknown;
}

export interface ChartPatternMark {
  timeUtcMs: number;
  availableAtUtcMs: number;
  price: number;
  direction?: string;
  kind: PriceActionKind | string;
}

export interface ChartStudyLevelRow {
  price: number;
  label: string;
  group?: string;
  state?: string;
}

export interface ChartAnchoredVwap {
  status?: string;
  points: Array<{ t: number; value: number }>;
}

export interface ChartRangeProfile {
  status?: string;
  bins: Array<{ low: number; high: number; volume: number }>;
}

export interface ChartTrendStudyRow {
  supertrend?: number | null;
  keltnerMid?: number | null;
  keltnerUpper?: number | null;
  keltnerLower?: number | null;
  [key: string]: number | null | undefined;
}

export interface ChartCalendarMarker {
  eventUtcMs: number;
  importance?: string;
  category?: string;
  eventName?: string;
  actual?: string;
}

interface CustomSeriesRenderParams {
  coordSys: { x: number; y: number; width: number; height: number };
}

interface CustomSeriesRenderApi {
  value: (dim: number) => number;
  coord: (val: [number, number]) => [number, number];
}

export interface UnifiedChartOptionInput {
  symbol: string;
  bars: ChartBarPoint[];
  payload: ChartPayloadLike;
  palette: ChartPalette;
  isDarkCanvas: boolean;
  priceDecimals: number;
  cleanChart: boolean;
  chartBatchCurrent: boolean;
  visibleOverlays: Record<OverlayKey, boolean>;
  subMode: SubMode;
  zoomStartIdx: number;
  zoomEndIdx: number;
  vpData: ChartVpData | null | undefined;
  keyLevelsData: KeyLevelsSnapshotDto | null | undefined;
  chartNotes: ChartNoteItem[];
  patternMarks: ChartPatternMark[];
  shownStudyLevels: ChartStudyLevelRow[];
  drawings: ChartDrawing[];
  selectedVwap: ChartAnchoredVwap | null | undefined;
  selectedProfile: ChartRangeProfile | null | undefined;
  trendStudies: ChartTrendStudyRow[];
  trendLineStudy: boolean;
  keltnerStudy: boolean;
  calendarMarkers: ChartCalendarMarker[];
  formatP: (v: number) => string;
}

export interface UnifiedChartSeriesItem {
  name?: string;
  type?: string;
  markPoint?: { data: Array<{ name?: string; tooltip?: { formatter: () => string }; [key: string]: unknown }>; [key: string]: unknown };
  [key: string]: unknown;
}

export interface UnifiedChartYAxisItem {
  min?: number | ((v: { min: number; max: number }) => number);
  max?: number | ((v: { min: number; max: number }) => number);
  [key: string]: unknown;
}

export interface UnifiedChartOption {
  series: UnifiedChartSeriesItem[];
  yAxis: UnifiedChartYAxisItem[];
  [key: string]: unknown;
}

/**
 * Pure ECharts option builder extracted from ChartView.vue (Architecture Refactoring Plan P1-C).
 * Preserves exact series ordering, z-layers, causal markers, HTML escaping, and dark/light theme styling.
 */
export function buildUnifiedChartOption(input: UnifiedChartOptionInput): UnifiedChartOption {
  const {
    symbol,
    bars: list,
    payload,
    palette: p,
    isDarkCanvas,
    priceDecimals,
    cleanChart,
    chartBatchCurrent,
    visibleOverlays,
    subMode,
    zoomStartIdx,
    zoomEndIdx,
    vpData,
    keyLevelsData,
    chartNotes,
    patternMarks,
    shownStudyLevels,
    drawings,
    selectedVwap,
    selectedProfile,
    trendStudies,
    trendLineStudy,
    keltnerStudy,
    calendarMarkers,
    formatP
  } = input;

  const times = list.map((b) => formatBjt(b.t).slice(0, 11));
  const ohlc = list.map((b) => [b.o, b.c, b.l, b.h]);
  const last = list[list.length - 1];
  const lastIsUp = last.c >= last.o;

  // Alpharsix background bands
  const markAreas: Array<[Record<string, unknown>, Record<string, unknown>]> = [];
  if (visibleOverlays.bands) {
    let spanStart = 0;
    for (let i = 1; i <= list.length; i++) {
      if (i === list.length || list[i].alpharsix !== list[spanStart].alpharsix) {
        const reg = list[spanStart].alpharsix || '';
        markAreas.push([
          { xAxis: spanStart, itemStyle: { color: p.alpharsixBands[reg] || 'transparent' } },
          { xAxis: i - 1 }
        ]);
        spanStart = i;
      }
    }
  }

  // Transition & AI markers
  const markPoints: Array<Record<string, unknown>> = [];
  if (visibleOverlays.signals) {
    for (let i = 1; i < list.length; i++) {
      if (
        list[i].alpharsix !== list[i - 1].alpharsix
        && (list[i].alpharsix === 'HIGH_VOL_TREND' || list[i].alpharsix === 'HIGH_VOL_CHOP')
      ) {
        const isBull = list[i].dir === 'BULLISH';
        const isBear = list[i].dir === 'BEARISH';
        if (isBull || isBear) {
          markPoints.push({
            coord: [i, isBull ? list[i].l : list[i].h],
            value: isBull ? '▲' : '▼',
            symbol: 'pin',
            symbolSize: 20,
            symbolRotate: isBull ? 180 : 0,
            itemStyle: { color: isBull ? p.up : p.accentOrange },
            label: { fontSize: 9, color: '#000', fontWeight: 'bold' }
          });
        }
      }
    }
    const aiNotes: ChartAiAssessment[] = payload.aiAssessments || [];
    const candleTimes = list.map((b) => ({ t: b.t, ct: typeof b.ct === 'number' ? b.ct : Number.NaN }));
    const perBar = new Map<number, ChartAiAssessment>();
    for (const assessment of aiNotes) {
      const index = assessmentMarkerAnchor(candleTimes, assessment.utcTimestampMs);
      if (index < 0) continue;
      const previous = perBar.get(index);
      if (
        !previous
        || (assessment.vetoRecommended && !previous.vetoRecommended)
        || (Boolean(assessment.vetoRecommended) === Boolean(previous.vetoRecommended)
          && assessment.utcTimestampMs > previous.utcTimestampMs)
      ) {
        perBar.set(index, assessment);
      }
    }
    for (const [index, assessment] of perBar) {
      markPoints.push({
        name: assessment.vetoRecommended ? 'AI 灰区否决建议' : 'AI 研判',
        coord: [index, list[index].h],
        value: assessment.vetoRecommended ? 'AI!' : 'AI',
        symbol: 'diamond',
        symbolSize: assessment.vetoRecommended ? 19 : 15,
        itemStyle: { color: assessment.vetoRecommended ? p.accentOrange : p.accentPurple },
        label: { fontSize: 8, color: '#fff' }
      });
    }
  }

  // User review notes pinned directly onto K-line bars
  if (!cleanChart && chartNotes.length > 0 && list.length > 0) {
    for (const note of chartNotes) {
      let bestI = -1;
      let bestDist = Infinity;
      for (let i = 0; i < list.length; i++) {
        const d = Math.abs(list[i].t - (note.barUtcMs || 0));
        if (d < bestDist) {
          bestDist = d;
          bestI = i;
        }
      }
      if (bestI >= 0) {
        const pinPrice = note.price > 0 ? note.price : list[bestI].h;
        const safeTag = escapeChartNoteText(note.tag) || '复盘标注';
        const safeContent = escapeChartNoteText(note.content);
        const safeDetail = escapeChartNoteText(`${formatBjt(note.barUtcMs)} BJT · ${pinPrice}`);
        markPoints.push({
          name: '📝 复盘标注',
          coord: [bestI, pinPrice],
          value: '📝',
          symbol: 'pin',
          symbolSize: 24,
          itemStyle: { color: p.accentBlue },
          label: { fontSize: 10, color: '#fff' },
          tooltip: {
            formatter: () =>
              `<b>📝 ${safeTag}</b><br/>${safeContent}<br/><span style="opacity:.75">${safeDetail}</span>`
          }
        });
      }
    }
  }

  // Live price line + optional VPVR POC horizontal reference line
  const mainMarkLines: Array<Record<string, unknown> | [Record<string, unknown>, Record<string, unknown>]> = [
    {
      yAxis: last.c,
      lineStyle: { color: lastIsUp ? p.up : p.down, type: 'dashed', width: 1 },
      label: {
        show: true,
        position: 'end',
        formatter: () => formatP(last.c),
        backgroundColor: lastIsUp ? p.up : p.down,
        color: isDarkCanvas ? '#000000' : '#ffffff',
        fontWeight: 'bold',
        fontFamily: MONO_FONT,
        fontSize: 11,
        padding: [3, 6],
        borderRadius: 4
      }
    }
  ];

  if (visibleOverlays.vpvr && vpData && vpData.pocPrice) {
    mainMarkLines.push({
      yAxis: vpData.pocPrice,
      lineStyle: { color: p.vpPoc, type: 'dotted', width: 1.2 },
      label: {
        show: true,
        position: 'insideStartTop',
        formatter: () => `POC ${formatP(vpData.pocPrice)}`,
        color: p.accentGold,
        backgroundColor: isDarkCanvas ? 'rgba(18, 18, 20, 0.80)' : 'rgba(255, 255, 255, 0.90)',
        fontFamily: MONO_FONT,
        fontSize: 10,
        padding: [2, 5],
        borderRadius: 4
      }
    });
  }

  if (!cleanChart && chartBatchCurrent) {
    const index = new Map<number, number>(list.map((bar, i) => [bar.t, i]));
    for (const point of patternMarks.slice(-24)) {
      const barIndex = index.get(point.timeUtcMs);
      if (barIndex == null) continue;
      const color = point.direction === 'BULLISH' ? p.up : point.direction === 'BEARISH' ? p.down : p.accentGray;
      const label = STUDY_LABELS[point.kind as PriceActionKind] ?? String(point.kind);
      markPoints.push({
        name: label,
        coord: [barIndex, point.price],
        value: label,
        symbol: 'circle',
        symbolSize: 8,
        itemStyle: { color },
        label: { show: false },
        tooltip: { formatter: () => `${label} · ${formatBjt(point.availableAtUtcMs)} BJT 确认` }
      });
    }
    for (const row of shownStudyLevels) {
      mainMarkLines.push({
        yAxis: row.price,
        lineStyle: {
          color: row.group === 'session' ? p.accentTeal : p.accentGold,
          type: row.state === 'IN_PROGRESS' ? 'dashed' : 'dotted',
          width: 1
        },
        label: { show: true, position: 'insideStartTop', formatter: () => row.label, color: p.axisLabel, fontSize: 10 }
      });
    }
    for (const segment of drawingSegments(drawings).slice(0, 200)) {
      const left = index.get(segment.from.timeMs);
      const right = index.get(segment.to.timeMs);
      if (left == null || right == null || segment.from.price <= 0 || segment.to.price <= 0) continue;
      mainMarkLines.push([
        { coord: [left, segment.from.price] },
        {
          coord: [right, segment.to.price],
          lineStyle: { color: segment.kind === 'fib' ? p.accentPurple : p.accentBlue },
          label: { formatter: segment.label }
        }
      ]);
    }
  }

  // Key Levels Confluence Zones, Bull/Bear Pivot & Liquidity Sweep Zones
  if (visibleOverlays.keyLevels && keyLevelsData) {
    appendKeyLevelsOverlay(keyLevelsData, formatP, markAreas, mainMarkLines, isDarkCanvas);
  }

  // Economic Calendar vertical markers
  if (visibleOverlays.calendar && list.length > 0) {
    calendarMarkers.forEach((ev: ChartCalendarMarker) => {
      let bestIdx = 0;
      let bestDist = Infinity;
      for (let i = 0; i < list.length; i++) {
        const d = Math.abs(list[i].t - ev.eventUtcMs);
        if (d < bestDist) {
          bestDist = d;
          bestIdx = i;
        }
      }
      const isHigh = String(ev.importance).toUpperCase() === 'HIGH';
      const shortTag = ev.category && ev.category !== 'OTHER' ? ev.category : (ev.eventName || '').slice(0, 8);
      mainMarkLines.push({
        xAxis: bestIdx,
        lineStyle: {
          color: isHigh ? p.calendarLine : p.accentBlue,
          type: 'dashed',
          width: isHigh ? 1.4 : 1
        },
        label: {
          show: true,
          position: 'insideEndTop',
          formatter: () => `★ ${shortTag}${ev.actual ? ` (${ev.actual})` : ''}`,
          color: '#ffffff',
          backgroundColor: isHigh ? p.accentOrange : p.accentBlue,
          fontFamily: MONO_FONT,
          fontWeight: 'bold',
          fontSize: 9.5,
          padding: [2, 6],
          borderRadius: 4
        }
      });
    });
  }

  const series: Array<Record<string, unknown>> = [
    {
      name: symbol,
      type: 'candlestick',
      xAxisIndex: 0,
      yAxisIndex: 0,
      z: 5,
      data: ohlc,
      barWidth: cleanChart ? '54%' : '64%',
      large: list.length >= 600,
      itemStyle: {
        color: p.up,
        color0: p.down,
        borderColor: p.up,
        borderColor0: p.down,
        borderColorDoji: isDarkCanvas ? '#c7c7cc' : '#515158',
        borderWidth: cleanChart ? 1 : 1.25
      },
      markArea: { silent: true, data: markAreas },
      markPoint: { data: markPoints },
      markLine: { symbol: ['none', 'none'], silent: true, animation: false, data: mainMarkLines }
    }
  ];

  // Right-anchored VPVR Volume Profile horizontal bars
  if (visibleOverlays.vpvr && vpData?.bins?.length) {
    const bins: ChartVpBin[] = vpData.bins;
    const maxTot = Math.max(...bins.map((b) => b.total || 0), 1);
    const vpSeriesData = bins.map((b) => [0, b.low, b.high, b.buy ?? 0, b.sell ?? 0, b.total ?? 0]);
    series.push({
      name: 'VPVR',
      type: 'custom',
      xAxisIndex: 0,
      yAxisIndex: 0,
      z: 2,
      silent: true,
      clip: true,
      renderItem: (params: CustomSeriesRenderParams, api: CustomSeriesRenderApi) => {
        const pLow = api.value(1);
        const pHigh = api.value(2);
        const buyV = api.value(3);
        const sellV = api.value(4);
        const totV = api.value(5);
        const yTop = api.coord([0, pHigh])[1];
        const yBot = api.coord([0, pLow])[1];
        const rectH = Math.max(1.5, Math.abs(yBot - yTop) - 1);
        const coordSys = params.coordSys;
        const maxBarW = coordSys.width * 0.18;
        const totalW = (totV / maxTot) * maxBarW;
        const buyW = totV > 0 ? totalW * (buyV / totV) : 0;
        const sellW = Math.max(0, totalW - buyW);
        const rightEdge = coordSys.x + coordSys.width;
        return {
          type: 'group',
          children: [
            {
              type: 'rect',
              shape: { x: rightEdge - totalW, y: Math.min(yTop, yBot), width: buyW, height: rectH },
              style: { fill: isDarkCanvas ? 'rgba(48, 209, 88, 0.22)' : 'rgba(36, 161, 72, 0.18)' }
            },
            {
              type: 'rect',
              shape: { x: rightEdge - sellW, y: Math.min(yTop, yBot), width: sellW, height: rectH },
              style: { fill: isDarkCanvas ? 'rgba(255, 69, 58, 0.22)' : 'rgba(224, 49, 38, 0.18)' }
            }
          ]
        };
      },
      data: vpSeriesData
    });
  }

  // Main Overlays: EMA 9 / 21 / 55 / 200
  if (visibleOverlays.ema) {
    series.push(
      { name: 'EMA9', type: 'line', xAxisIndex: 0, yAxisIndex: 0, z: 6, data: list.map((b) => b.ema9 ?? null), showSymbol: false, lineStyle: { width: 1.15, color: p.accentGold }, silent: true },
      { name: 'EMA21', type: 'line', xAxisIndex: 0, yAxisIndex: 0, z: 6, data: list.map((b) => b.ema21 ?? null), showSymbol: false, lineStyle: { width: 1.15, color: p.accentPurple }, silent: true },
      { name: 'EMA55', type: 'line', xAxisIndex: 0, yAxisIndex: 0, z: 6, data: list.map((b) => b.ema55 ?? null), showSymbol: false, lineStyle: { width: 1.1, color: p.accentBlue }, silent: true },
      { name: 'EMA200', type: 'line', xAxisIndex: 0, yAxisIndex: 0, z: 6, data: list.map((b) => b.ema200 ?? null), showSymbol: false, lineStyle: { width: 1.1, color: p.accentGray, type: 'dashed' }, silent: true }
    );
  }

  // Main Overlay: BOLL (20, 2)
  if (visibleOverlays.boll) {
    series.push(
      { name: 'BOLL_UP', type: 'line', xAxisIndex: 0, yAxisIndex: 0, z: 4, data: list.map((b) => b.bollUp ?? null), showSymbol: false, lineStyle: { width: 1, color: p.accentOrange }, silent: true },
      { name: 'BOLL_MID', type: 'line', xAxisIndex: 0, yAxisIndex: 0, z: 4, data: list.map((b) => b.bollMid ?? null), showSymbol: false, lineStyle: { width: 1, color: p.accentGold, type: 'dashed' }, silent: true },
      { name: 'BOLL_LOW', type: 'line', xAxisIndex: 0, yAxisIndex: 0, z: 4, data: list.map((b) => b.bollLow ?? null), showSymbol: false, lineStyle: { width: 1, color: p.accentOrange }, silent: true }
    );
  }

  // Main Overlay: Session VWAP
  if (visibleOverlays.vwap) {
    series.push({
      name: 'VWAP',
      type: 'line',
      xAxisIndex: 0,
      yAxisIndex: 0,
      z: 6,
      data: list.map((b) => b.vwap ?? null),
      showSymbol: false,
      lineStyle: { width: 1.35, color: p.accentTeal },
      silent: true
    });
  }

  if (!cleanChart && selectedVwap?.status === 'READY') {
    const match = new Map(selectedVwap.points.map((point) => [point.t, point.value]));
    series.push({
      name: '锚定 VWAP',
      type: 'line',
      xAxisIndex: 0,
      yAxisIndex: 0,
      showSymbol: false,
      connectNulls: false,
      data: list.map((b) => match.get(b.t) ?? null),
      lineStyle: { color: p.accentPurple, width: 1.3 }
    });
  }
  if (!cleanChart && selectedProfile?.status === 'READY') {
    const rows = selectedProfile.bins;
    const max = Math.max(1, ...rows.map((row) => row.volume));
    series.push({
      name: '区间近似筹码',
      type: 'custom',
      xAxisIndex: 0,
      yAxisIndex: 0,
      z: 2,
      silent: true,
      clip: true,
      data: rows.map((row) => [0, row.low, row.high, row.volume]),
      renderItem: (params: CustomSeriesRenderParams, api: CustomSeriesRenderApi) => {
        const a = api.coord([0, api.value(1)])[1];
        const b = api.coord([0, api.value(2)])[1];
        const width = (api.value(3) / max) * params.coordSys.width * 0.18;
        return {
          type: 'rect',
          shape: {
            x: params.coordSys.x + params.coordSys.width - width,
            y: Math.min(a, b),
            width,
            height: Math.max(1, Math.abs(a - b) - 1)
          },
          style: { fill: isDarkCanvas ? 'rgba(175,105,250,0.26)' : 'rgba(138,71,220,0.22)' }
        };
      }
    });
  }

  // Main Overlay: Capital Bomb Bubbles
  if (visibleOverlays.bombs) {
    const bombSeries = buildCapitalBombSeries(list, isDarkCanvas);
    if (bombSeries) {
      series.push(bombSeries);
    }
  }

  if (trendStudies.length) {
    const items = [
      { name: 'Supertrend (10,3)', key: 'supertrend', show: trendLineStudy, color: p.up },
      { name: '肯特纳中线', key: 'keltnerMid', show: keltnerStudy, color: p.accentGray },
      { name: '肯特纳上轨', key: 'keltnerUpper', show: keltnerStudy, color: p.accentTeal },
      { name: '肯特纳下轨', key: 'keltnerLower', show: keltnerStudy, color: p.accentTeal }
    ] as const;
    for (const item of items) {
      if (item.show) {
        series.push({
          name: item.name,
          type: 'line',
          xAxisIndex: 0,
          yAxisIndex: 0,
          data: trendStudies.map((row) => row[item.key]),
          lineStyle: { color: item.color, width: 1.2 },
          showSymbol: false,
          connectNulls: false,
          silent: true
        });
      }
    }
  }

  // Sub-chart series (skipped entirely when subMode === 'NONE' for true 0-indicator mode)
  const hasSubChart = subMode !== 'NONE';
  let subYMin: number | undefined = undefined;
  let subYMax: number | undefined = undefined;

  if (subMode === 'MACD') {
    series.push(
      {
        name: 'HIST',
        type: 'bar',
        xAxisIndex: 1,
        yAxisIndex: 1,
        barMaxWidth: 8,
        data: list.map((b) => ({
          value: b.macdHist ?? 0,
          itemStyle: { color: (b.macdHist ?? 0) >= 0 ? p.upFade : p.downFade }
        }))
      },
      { name: 'DIF', type: 'line', xAxisIndex: 1, yAxisIndex: 1, showSymbol: false, lineStyle: { width: 1.25, color: p.accentGold }, data: list.map((b) => b.macd ?? null) },
      { name: 'DEA', type: 'line', xAxisIndex: 1, yAxisIndex: 1, showSymbol: false, lineStyle: { width: 1.25, color: p.accentPurple }, data: list.map((b) => b.macdSig ?? null) }
    );
  } else if (subMode === 'RSI') {
    subYMin = 0;
    subYMax = 100;
    series.push({
      name: 'RSI14',
      type: 'line',
      xAxisIndex: 1,
      yAxisIndex: 1,
      showSymbol: false,
      lineStyle: { width: 1.4, color: p.accentBlue },
      data: list.map((b) => b.rsi ?? null),
      markLine: {
        symbol: ['none', 'none'],
        silent: true,
        animation: false,
        data: [
          { yAxis: 70, lineStyle: { color: p.downFade, type: 'dashed' }, label: { show: false } },
          { yAxis: 30, lineStyle: { color: p.upFade, type: 'dashed' }, label: { show: false } }
        ]
      }
    });
  } else if (subMode === 'KDJ') {
    series.push(
      {
        name: 'K',
        type: 'line',
        xAxisIndex: 1,
        yAxisIndex: 1,
        showSymbol: false,
        lineStyle: { width: 1.25, color: p.accentGold },
        data: list.map((b) => b.kdjK ?? null),
        markLine: {
          symbol: ['none', 'none'],
          silent: true,
          animation: false,
          data: [
            { yAxis: 80, lineStyle: { color: p.downFade, type: 'dashed' }, label: { show: false } },
            { yAxis: 20, lineStyle: { color: p.upFade, type: 'dashed' }, label: { show: false } }
          ]
        }
      },
      { name: 'D', type: 'line', xAxisIndex: 1, yAxisIndex: 1, showSymbol: false, lineStyle: { width: 1.25, color: p.accentBlue }, data: list.map((b) => b.kdjD ?? null) },
      { name: 'J', type: 'line', xAxisIndex: 1, yAxisIndex: 1, showSymbol: false, lineStyle: { width: 1.2, color: p.accentPurple }, data: list.map((b) => b.kdjJ ?? null) }
    );
  } else if (subMode === 'VOL') {
    series.push({
      name: 'VOL',
      type: 'bar',
      xAxisIndex: 1,
      yAxisIndex: 1,
      barMaxWidth: 10,
      data: list.map((b) => ({
        value: b.vol ?? 0,
        itemStyle: { color: b.c >= b.o ? p.upFade : p.downFade }
      }))
    });
  } else if (subMode === 'ATR') {
    series.push({
      name: 'ATR14',
      type: 'line',
      xAxisIndex: 1,
      yAxisIndex: 1,
      showSymbol: false,
      connectNulls: false,
      data: list.map((b) => (Number.isFinite(b.atr14) && b.atr14 >= 0 ? b.atr14 : null)),
      lineStyle: { color: p.accentGold, width: 1.3 }
    });
  } else if (subMode === 'ORDERFLOW') {
    series.push(...buildOrderFlowSubSeries(list, isDarkCanvas));
  } else if (subMode === 'ALPHARSIX') {
    series.push(
      { name: 'R_ATR', type: 'line', xAxisIndex: 1, yAxisIndex: 1, showSymbol: false, lineStyle: { width: 1.3, color: p.accentBlue }, data: list.map((b) => b.atrRatio) },
      { name: 'ER', type: 'line', xAxisIndex: 1, yAxisIndex: 1, showSymbol: false, lineStyle: { width: 1.3, color: p.up }, data: list.map((b) => b.er) },
      { name: 'ADX/100', type: 'line', xAxisIndex: 1, yAxisIndex: 1, showSymbol: false, lineStyle: { width: 1.2, color: p.accentGold }, data: list.map((b) => (b.adx == null ? null : +(b.adx / 100).toFixed(3))) },
      { name: 'CHOP/100', type: 'line', xAxisIndex: 1, yAxisIndex: 1, showSymbol: false, lineStyle: { width: 1.2, color: p.accentOrange }, data: list.map((b) => (b.chop == null ? null : +(b.chop / 100).toFixed(3))) }
    );
  }

  const grid = hasSubChart
    ? [
        { left: 12, right: 76, top: 56, height: '59%', show: true, backgroundColor: p.canvasBg, borderWidth: 0 },
        { left: 12, right: 76, top: '75%', height: '18%', show: true, backgroundColor: p.canvasBg, borderWidth: 0 }
      ]
    : [
        { left: 12, right: 76, top: 48, bottom: 52, show: true, backgroundColor: p.canvasBg, borderWidth: 0 }
      ];

  const xAxis = hasSubChart
    ? [
        {
          type: 'category',
          gridIndex: 0,
          data: times,
          boundaryGap: true,
          axisLine: { lineStyle: { color: p.axisLine } },
          axisTick: { show: false },
          axisLabel: { show: false },
          splitLine: { show: false }
        },
        {
          type: 'category',
          gridIndex: 1,
          data: times,
          boundaryGap: true,
          axisLine: { lineStyle: { color: p.axisLine } },
          axisTick: { lineStyle: { color: p.axisLine } },
          axisLabel: { color: p.axisLabel, fontSize: 10.5, fontFamily: MONO_FONT },
          splitLine: { show: true, lineStyle: { color: p.splitLine, type: 'dashed' } }
        }
      ]
    : [
        {
          type: 'category',
          gridIndex: 0,
          data: times,
          boundaryGap: true,
          axisLine: { lineStyle: { color: p.axisLine } },
          axisTick: { lineStyle: { color: p.axisLine } },
          axisLabel: { color: p.axisLabel, fontSize: 10.5, fontFamily: MONO_FONT },
          splitLine: { show: false }
        }
      ];

  const mainYAxis = {
    scale: true,
    gridIndex: 0,
    position: 'right',
    axisLine: { show: true, lineStyle: { color: p.axisLine } },
    axisTick: { show: false },
    splitLine: { show: true, lineStyle: { color: p.splitLine, type: 'dashed' } },
    axisLabel: {
      color: p.axisLabel,
      fontSize: 11,
      fontFamily: MONO_FONT,
      formatter: (val: number) => val.toFixed(priceDecimals)
    }
  };

  const yAxis = hasSubChart
    ? [
        mainYAxis,
        {
          scale: subYMin == null,
          min: subYMin,
          max: subYMax,
          gridIndex: 1,
          position: 'right',
          splitNumber: 3,
          axisLine: { show: true, lineStyle: { color: p.axisLine } },
          axisTick: { show: false },
          splitLine: { show: true, lineStyle: { color: p.splitLine, type: 'dashed' } },
          axisLabel: {
            color: p.axisLabel,
            fontSize: 10,
            fontFamily: MONO_FONT
          }
        }
      ]
    : [mainYAxis];

  const zoomAxisIndices = hasSubChart ? [0, 1] : [0];

  return {
    animation: false,
    backgroundColor: p.canvasBg,
    tooltip: {
      trigger: 'axis',
      axisPointer: {
        type: 'cross',
        lineStyle: { color: p.axisPointerLine, width: 1, type: 'dashed' },
        crossStyle: { color: p.axisPointerLine, width: 1, type: 'dashed' },
        label: {
          backgroundColor: p.axisPointerLabelBg,
          borderColor: p.axisLine,
          borderWidth: 1,
          color: p.axisPointerLabelText,
          fontFamily: MONO_FONT,
          fontSize: 11
        }
      },
      formatter: () => '',
      backgroundColor: 'transparent',
      borderWidth: 0,
      extraCssText: 'box-shadow: none; pointer-events: none;'
    },
    ...(hasSubChart ? { axisPointer: { link: [{ xAxisIndex: 'all' }] } } : {}),
    grid,
    xAxis,
    yAxis,
    dataZoom: [
      {
        type: 'inside',
        xAxisIndex: zoomAxisIndices,
        startValue: zoomStartIdx,
        endValue: zoomEndIdx,
        zoomOnMouseWheel: true,
        moveOnMouseMove: true,
        moveOnMouseWheel: false,
        preventDefaultMouseMove: true
      },
      {
        type: 'slider',
        xAxisIndex: zoomAxisIndices,
        startValue: zoomStartIdx,
        endValue: zoomEndIdx,
        bottom: 4,
        left: 12,
        right: 76,
        height: 18,
        backgroundColor: p.dataZoomBg,
        borderColor: p.dataZoomBorder,
        fillerColor: p.dataZoomFiller,
        handleStyle: { color: p.dataZoomHandle, borderColor: p.dataZoomHandle },
        dataBackground: {
          lineStyle: { color: p.axisLine, width: 1 },
          areaStyle: { color: p.splitLine }
        },
        selectedDataBackground: {
          lineStyle: { color: p.accentBlue, width: 1 },
          areaStyle: { color: p.dataZoomFiller }
        },
        textStyle: { color: p.axisLabel, fontSize: 10 }
      }
    ],
    series
  };
}
