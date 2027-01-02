import { createApp } from 'vue';
import { createPinia } from 'pinia';
import 'element-plus/dist/index.css';
import 'element-plus/theme-chalk/dark/css-vars.css';
import { installElementPlus } from './config/elementPlusRegistry';
import { ICON_REGISTRY } from './config/iconRegistry';
import App from './App.vue';
import router from './router';
import { bootstrapTheme } from './stores/themeStore';
import './styles/theme.css';

bootstrapTheme();

const app = createApp(App);
for (const [key, component] of Object.entries(ICON_REGISTRY)) {
  app.component(key, component);
}
app.use(createPinia());
app.use(router);
installElementPlus(app);
app.mount('#app');
