/**
 * Unified Apple HIG ECharts Palette for both:
 *  - ChartView (Deep Space OLED Dark default + optional Apple Light Frost)
 *  - ScorecardView (syncs automatically with global Apple Dark / Apple Light theme)
 */

export interface ChartPalette {
  dark: boolean;
  canvasBg: string;
  axisLine: string;
  splitLine: string;
  axisLabel: string;
  axisPointerLine: string;
  axisPointerLabelBg: string;
  axisPointerLabelText: string;
  tooltipBg: string;
  tooltipBorder: string;
  tooltipText: string;
  up: string;
  down: string;
  upFade: string;
  downFade: string;
  accentBlue: string;
  accentOrange: string;
  accentGold: string;
  accentPurple: string;
  accentTeal: string;
  accentGray: string;
  vpNormal: string;
  vpValueArea: string;
  vpPoc: string;
  dataZoomBg: string;
  dataZoomBorder: string;
  dataZoomFiller: string;
  dataZoomHandle: string;
  calendarLine: string;
  calendarLabelBg: string;
  calendarLabelText: string;
  alpharsixBands: Record<string, string>;
  alpharsixSolid: Record<string, string>;
  heatmapRange: string[];
  heatmapText: string;
}

export const DARK_CHART_PALETTE: ChartPalette = {
  dark: true,
  canvasBg: '#08080a',
  axisLine: 'rgba(255, 255, 255, 0.10)',
  splitLine: 'rgba(255, 255, 255, 0.055)',
  axisLabel: '#8e8e93',
  axisPointerLine: 'rgba(255, 255, 255, 0.32)',
  axisPointerLabelBg: '#2c2c2e',
  axisPointerLabelText: '#f5f5f7',
  tooltipBg: 'rgba(28, 28, 30, 0.90)',
  tooltipBorder: 'rgba(255, 255, 255, 0.12)',
  tooltipText: '#f5f5f7',
  up: '#30d158',
  down: '#ff453a',
  upFade: 'rgba(48, 209, 88, 0.48)',
  downFade: 'rgba(255, 69, 58, 0.48)',
  accentBlue: '#0a84ff',
  accentOrange: '#ff9f0a',
  accentGold: '#ffd60a',
  accentPurple: '#bf5af2',
  accentTeal: '#64d2ff',
  accentGray: '#8e8e93',
  vpNormal: 'rgba(142, 142, 147, 0.22)',
  vpValueArea: 'rgba(10, 132, 255, 0.36)',
  vpPoc: 'rgba(255, 214, 10, 0.85)',
  dataZoomBg: '#121214',
  dataZoomBorder: 'rgba(255, 255, 255, 0.10)',
  dataZoomFiller: 'rgba(10, 132, 255, 0.16)',
  dataZoomHandle: '#0a84ff',
  calendarLine: 'rgba(255, 159, 10, 0.72)',
  calendarLabelBg: 'rgba(255, 159, 10, 0.18)',
  calendarLabelText: '#ffd60a',
  alpharsixBands: {
    HIGH_VOL_TREND: 'rgba(48, 209, 88, 0.075)',
    HIGH_VOL_CHOP: 'rgba(255, 159, 10, 0.085)',
    NORMAL_MOMENTUM: 'rgba(10, 132, 255, 0.065)',
    LOW_VOL_RANGE: 'rgba(142, 142, 147, 0.045)',
    HALT: 'rgba(255, 69, 58, 0.13)',
  },
  alpharsixSolid: {
    HIGH_VOL_TREND: '#30d158',
    HIGH_VOL_CHOP: '#ff9f0a',
    NORMAL_MOMENTUM: '#0a84ff',
    LOW_VOL_RANGE: '#636366',
    HALT: '#ff453a',
  },
  heatmapRange: ['#1c1c1e', '#1e3a5f', '#0a84ff', '#64d2ff'],
  heatmapText: '#f5f5f7',
};

export const LIGHT_CHART_PALETTE: ChartPalette = {
  dark: false,
  canvasBg: '#ffffff',
  axisLine: 'rgba(0, 0, 0, 0.10)',
  splitLine: 'rgba(0, 0, 0, 0.055)',
  axisLabel: '#6e6e73',
  axisPointerLine: 'rgba(0, 0, 0, 0.28)',
  axisPointerLabelBg: '#1d1d1f',
  axisPointerLabelText: '#ffffff',
  tooltipBg: 'rgba(255, 255, 255, 0.94)',
  tooltipBorder: 'rgba(0, 0, 0, 0.10)',
  tooltipText: '#1d1d1f',
  up: '#24a148',
  down: '#e03126',
  upFade: 'rgba(36, 161, 72, 0.42)',
  downFade: 'rgba(224, 49, 38, 0.42)',
  accentBlue: '#007aff',
  accentOrange: '#d97706',
  accentGold: '#b47b00',
  accentPurple: '#9b3fd1',
  accentTeal: '#0088b8',
  accentGray: '#6e6e73',
  vpNormal: 'rgba(142, 142, 147, 0.18)',
  vpValueArea: 'rgba(0, 122, 255, 0.24)',
  vpPoc: 'rgba(217, 119, 6, 0.80)',
  dataZoomBg: '#f5f5f7',
  dataZoomBorder: 'rgba(0, 0, 0, 0.08)',
  dataZoomFiller: 'rgba(0, 122, 255, 0.14)',
  dataZoomHandle: '#007aff',
  calendarLine: 'rgba(217, 119, 6, 0.72)',
  calendarLabelBg: 'rgba(255, 149, 0, 0.14)',
  calendarLabelText: '#b45309',
  alpharsixBands: {
    HIGH_VOL_TREND: 'rgba(52, 199, 89, 0.08)',
    HIGH_VOL_CHOP: 'rgba(255, 149, 0, 0.09)',
    NORMAL_MOMENTUM: 'rgba(0, 122, 255, 0.07)',
    LOW_VOL_RANGE: 'rgba(142, 142, 147, 0.06)',
    HALT: 'rgba(255, 59, 48, 0.11)',
  },
  alpharsixSolid: {
    HIGH_VOL_TREND: '#24a148',
    HIGH_VOL_CHOP: '#d97706',
    NORMAL_MOMENTUM: '#007aff',
    LOW_VOL_RANGE: '#8e8e93',
    HALT: '#e03126',
  },
  heatmapRange: ['#f2f2f7', '#bfdbfe', '#3b82f6', '#007aff'],
  heatmapText: '#1d1d1f',
};

export function getChartPalette(dark: boolean): ChartPalette {
  return dark ? DARK_CHART_PALETTE : LIGHT_CHART_PALETTE;
}
