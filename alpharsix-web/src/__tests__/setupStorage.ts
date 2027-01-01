import { config } from '@vue/test-utils';
import type { App, Plugin } from 'vue';
import ElementPlus from 'element-plus';
import { ICON_REGISTRY } from '@/config/iconRegistry';

function createMemoryStorage(): Storage {
  const store = new Map<string, string>();
  return {
    get length() {
      return store.size;
    },
    clear() {
      store.clear();
    },
    getItem(key: string) {
      return store.has(key) ? store.get(key)! : null;
    },
    key(index: number) {
      return Array.from(store.keys())[index] ?? null;
    },
    removeItem(key: string) {
      store.delete(key);
    },
    setItem(key: string, value: string) {
      store.set(String(key), String(value));
    }
  };
}

if (typeof window !== 'undefined' && typeof window.localStorage?.clear !== 'function') {
  const storage = createMemoryStorage();
  Object.defineProperty(window, 'localStorage', { value: storage, configurable: true });
  Object.defineProperty(globalThis, 'localStorage', { value: storage, configurable: true });
}

const elementPlusOncePlugin: Plugin = {
  install(app: App) {
    if (!app.component('ElButton')) {
      ElementPlus.install?.(app);
    }
    for (const [name, comp] of Object.entries(ICON_REGISTRY)) {
      if (!app.component(name)) {
        app.component(name, comp);
      }
    }
  }
};

if (!config.global.plugins.includes(elementPlusOncePlugin)) {
  config.global.plugins.push(elementPlusOncePlugin);
}
