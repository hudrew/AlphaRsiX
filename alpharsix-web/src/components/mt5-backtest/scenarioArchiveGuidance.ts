export interface ScenarioArchiveOption {
  archiveId: string;
  name?: string;
  formatDetected?: string;
}

export function isLegacyReport(source: {formatDetected?: string}) {
  return /HTML|XML/i.test(source.formatDetected ?? '');
}

export function scenarioArchiveLabel(source: {formatDetected?: string}, name: string): string {
  if (isLegacyReport(source)) return name + '（旧格式，需规范化）';
  if (/JSON/i.test(source.formatDetected ?? '')) return name + '（JSON，待校验）';
  return name;
}

export function isArchiveAdmissionError(message: string): boolean {
  return /规范化|明确(?:登记为)?\s*USD|明确的\s*UTC|可核对的\s*UTC|成交明细不完整|成交超出声明|回测起止日期无效|逐笔净收益.*汇总|归档文件缺失或过大|缺少归档成交记录/i.test(message);
}
