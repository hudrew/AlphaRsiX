import { ref, computed, watch, type Ref } from 'vue';
import { ElMessage, ElNotification } from 'element-plus';
import { apiRequest } from '@/api/client';
import type { AlertConfig, AlertPersistenceInfo, AlertStatus, LiveAlert } from '@/types/alpharsix';
import { reportClientIssue } from '@/utils/diagnostics';

function readBoolPref(key: string, fallback: boolean): boolean {
  try {
    const raw = window.localStorage.getItem(key);
    if (raw === null) return fallback;
    return raw === 'true';
  } catch (err: unknown) {
    reportClientIssue('useAlertModule:readBoolPref', err, { key });
    return fallback;
  }
}

function writeBoolPref(key: string, value: boolean) {
  try {
    window.localStorage.setItem(key, value ? 'true' : 'false');
  } catch (err: unknown) {
    reportClientIssue('useAlertModule:writeBoolPref', err, { key });
  }
}

function severityRank(sev?: string): number {
  const s = String(sev || 'INFO').toUpperCase();
  if (s === 'HIGH') return 2;
  if (s === 'MEDIUM') return 1;
  return 0;
}

export function createAlertModule(apiOnline: Ref<boolean>) {
  const liveAlerts = ref<LiveAlert[]>([]);
  const alertStates = ref<Record<string, AlertStatus>>({});
  const alertQuality = ref<Record<string, unknown> | null>(null);
  const customAlertRules = ref<Array<Record<string, unknown>>>([]);
  const alertConfig = ref<AlertConfig | null>(null);
  const alertPersistence = ref<AlertPersistenceInfo | null>(null);
  const indicatorEngineEnabled = ref(true);

  const alertDrawerOpen = ref(false);
  const unreadAlertCount = ref(0);
  const alertPopupEnabled = ref(readBoolPref('mr_alert_popup', true));
  const alertSoundEnabled = ref(readBoolPref('mr_alert_sound', true));
  const desktopNotifyEnabled = ref(readBoolPref('mr_alert_desktop', false));

  watch(alertPopupEnabled, (v) => writeBoolPref('mr_alert_popup', v));
  watch(alertSoundEnabled, (v) => writeBoolPref('mr_alert_sound', v));
  watch(desktopNotifyEnabled, (v) => writeBoolPref('mr_alert_desktop', v));

  let sharedAudioCtx: AudioContext | null = null;
  let alertsBootstrapped = false;
  const MAX_SEEN_ALERTS = 500;
  const seenAlertIds = new Set<string>();

  function rememberAlertId(id: string) {
    if (!id) return;
    if (seenAlertIds.size >= MAX_SEEN_ALERTS) {
      const oldest = seenAlertIds.values().next().value;
      if (oldest !== undefined) seenAlertIds.delete(oldest);
    }
    seenAlertIds.add(id);
  }

  function isSymbolAlertEnabled(symbol: string): boolean {
    const cfg = alertConfig.value;
    if (!cfg) return true;
    if (cfg.enabled === false) return false;
    const list: string[] = Array.isArray(cfg.monitoredSymbols) ? cfg.monitoredSymbols : [];
    if (list.length === 0) return true;
    return list.includes(String(symbol || '').toUpperCase());
  }

  function isAlertMatchedByConfig(sig: LiveAlert): boolean {
    if (sig?.category === 'CUSTOM_ALERT') return true;
    const cfg = alertConfig.value;
    if (!cfg) return true;
    if (cfg.enabled === false) return false;
    if (!isSymbolAlertEnabled(sig?.symbol || '')) return false;
    const tfs: string[] = Array.isArray(cfg.monitoredTimeframes) ? cfg.monitoredTimeframes : [];
    if (tfs.length > 0 && !tfs.includes(String(sig?.timeframe || '').toUpperCase())) return false;
    if (severityRank(sig?.severity) < severityRank(cfg.minSeverity)) return false;
    return true;
  }

  const activeLiveAlerts = computed(() =>
    liveAlerts.value.filter((a) => isAlertMatchedByConfig(a))
  );

  function playAlertChime(force = false) {
    if (!force && !alertSoundEnabled.value) return;
    try {
      const AudioCtx = window.AudioContext || (window as unknown as { webkitAudioContext?: typeof AudioContext }).webkitAudioContext;
      if (!AudioCtx) return;
      if (!sharedAudioCtx || sharedAudioCtx.state === 'closed') {
        sharedAudioCtx = new AudioCtx();
      }
      const ctx = sharedAudioCtx;
      if (ctx.state === 'suspended') {
        void ctx.resume().catch(() => {});
      }
      const osc = ctx.createOscillator();
      const gain = ctx.createGain();
      osc.type = 'sine';
      osc.frequency.setValueAtTime(880, ctx.currentTime);
      osc.frequency.exponentialRampToValueAtTime(1320, ctx.currentTime + 0.12);
      gain.gain.setValueAtTime(0.08, ctx.currentTime);
      gain.gain.exponentialRampToValueAtTime(0.001, ctx.currentTime + 0.28);
      osc.connect(gain);
      gain.connect(ctx.destination);
      osc.start();
      osc.stop(ctx.currentTime + 0.3);
    } catch (err: unknown) {
      reportClientIssue('useAlertModule:playAlertChime', err);
    }
  }

  async function toggleDesktopNotify(enable: boolean) {
    if (!enable) {
      desktopNotifyEnabled.value = false;
      return;
    }
    if (!('Notification' in window)) {
      ElMessage.warning('当前浏览器不支持系统桌面通知');
      desktopNotifyEnabled.value = false;
      return;
    }
    if (Notification.permission === 'granted') {
      desktopNotifyEnabled.value = true;
      return;
    }
    const perm = await Notification.requestPermission();
    desktopNotifyEnabled.value = perm === 'granted';
    if (perm !== 'granted') {
      ElMessage.warning('浏览器桌面通知权限未授予，已保留站内弹窗与声音提醒');
    }
  }

  function processIncomingAlerts(alerts: LiveAlert[]) {
    liveAlerts.value = alerts;
    const matched = alerts.filter((a) => isAlertMatchedByConfig(a));
    if (!alertsBootstrapped) {
      alerts.forEach((a) => rememberAlertId(a.alertId));
      unreadAlertCount.value = Math.min(matched.length, 99);
      alertsBootstrapped = true;
      return;
    }
    const fresh: LiveAlert[] = [];
    for (const a of alerts) {
      if (a?.alertId && !seenAlertIds.has(a.alertId)) {
        rememberAlertId(a.alertId);
        if (isAlertMatchedByConfig(a)) {
          fresh.push(a);
        }
      }
    }
    if (fresh.length > 0) {
      unreadAlertCount.value = Math.min(99, unreadAlertCount.value + fresh.length);
      playAlertChime();
      if (alertPopupEnabled.value || desktopNotifyEnabled.value) {
        fresh.slice(0, 3).forEach((sig) => {
          if (alertPopupEnabled.value) {
            ElNotification({
              title: sig.title || `${sig.symbol} 指标信号`,
              message: sig.message,
              type: sig.severity === 'HIGH' ? 'warning' : 'info',
              duration: 5000
            });
          }
          if (desktopNotifyEnabled.value && 'Notification' in window && Notification.permission === 'granted') {
            try {
              new Notification(sig.title || `${sig.symbol} 指标信号`, { body: sig.message });
            } catch (err: unknown) {
              reportClientIssue('useAlertModule:desktopNotification', err);
            }
          }
        });
      }
    }
  }

  async function refreshAlertConfig() {
    if (!apiOnline.value) return;
    try {
      const res = await apiRequest('/alerts/config');
      indicatorEngineEnabled.value = res.indicatorEnabled !== false;
      alertConfig.value = res.alerts || null;
      alertPersistence.value = res.persistence || null;
      if (alertsBootstrapped && unreadAlertCount.value > activeLiveAlerts.value.length) {
        unreadAlertCount.value = Math.min(activeLiveAlerts.value.length, 99);
      }
    } catch (err: unknown) {
      reportClientIssue('useAlertModule:refreshAlertConfig', err);
    }
  }

  async function saveAlertConfig(nextAlerts: AlertConfig) {
    const res = await apiRequest('/alerts/config', 'PUT', { alerts: nextAlerts });
    indicatorEngineEnabled.value = res.indicatorEnabled !== false;
    alertConfig.value = res.alerts || nextAlerts;
    if (res.persistence) alertPersistence.value = res.persistence;
    unreadAlertCount.value = Math.min(unreadAlertCount.value, activeLiveAlerts.value.length);
    return res;
  }

  async function refreshCustomAlerts() {
    if (!apiOnline.value) return;
    try {
      const res = await apiRequest('/alerts/custom');
      customAlertRules.value = Array.isArray(res?.rules) ? res.rules : [];
    } catch (err: unknown) {
      reportClientIssue('useAlertModule:refreshCustomAlerts', err);
    }
  }

  async function ackAlerts(alertIds: string[], status: AlertStatus, note?: string) {
    const res = await apiRequest('/alerts/ack', 'POST', { alertIds, status, note });
    if (res?.alertStates) {
      alertStates.value = res.alertStates;
    }
    return res;
  }

  function markAlertsRead() {
    unreadAlertCount.value = 0;
  }

  function disposeAlertAudio() {
    if (sharedAudioCtx && sharedAudioCtx.state !== 'closed') {
      void sharedAudioCtx.close().catch(() => {});
      sharedAudioCtx = null;
    }
  }

  return {
    liveAlerts,
    alertStates,
    alertQuality,
    customAlertRules,
    activeLiveAlerts,
    alertConfig,
    alertPersistence,
    indicatorEngineEnabled,
    alertDrawerOpen,
    unreadAlertCount,
    alertPopupEnabled,
    alertSoundEnabled,
    desktopNotifyEnabled,
    isSymbolAlertEnabled,
    isAlertMatchedByConfig,
    processIncomingAlerts,
    refreshAlertConfig,
    saveAlertConfig,
    refreshCustomAlerts,
    ackAlerts,
    markAlertsRead,
    playAlertChime,
    toggleDesktopNotify,
    disposeAlertAudio
  };
}
