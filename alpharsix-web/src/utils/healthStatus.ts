export type HealthTagType = 'success' | 'warning' | 'danger' | 'info';

/**
 * Shared health status badge & indicator dot mappers for K-line and external data sources.
 */
export function healthDotClass(status?: string): string {
  switch (String(status || '').toUpperCase()) {
    case 'HEALTHY':
      return 'dot-HEALTHY';
    case 'DEGRADED':
    case 'STALE':
      return 'dot-DEGRADED';
    case 'UNHEALTHY':
      return 'dot-UNHEALTHY';
    case 'DISABLED':
      return 'dot-DISABLED';
    default:
      return 'dot-UNKNOWN';
  }
}

export function healthTagType(status?: string): HealthTagType {
  switch (String(status || '').toUpperCase()) {
    case 'HEALTHY':
    case 'ONLINE':
      return 'success';
    case 'DEGRADED':
    case 'STALE':
      return 'warning';
    case 'UNHEALTHY':
    case 'OFFLINE':
      return 'danger';
    default:
      return 'info';
  }
}

export function healthLabel(status?: string): string {
  switch (String(status || '').toUpperCase()) {
    case 'HEALTHY':
      return '健康正常';
    case 'DEGRADED':
      return '偶发异常';
    case 'STALE':
      return '数据陈旧';
    case 'UNHEALTHY':
      return '故障不可用';
    case 'DISABLED':
      return '已禁用';
    default:
      return '待探测';
  }
}
