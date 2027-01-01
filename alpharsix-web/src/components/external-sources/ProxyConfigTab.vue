<template>
  <div class="tab-body">
    <div class="proxy-grid">
      <el-form label-position="top" size="small" style="max-width: 680px">
        <div class="form-row-2">
          <el-form-item label="全局出网代理模式">
            <el-select v-model="proxyForm.mode" style="width: 100%">
              <el-option label="ENV（继承容器 HTTP_PROXY / HTTPS_PROXY）" value="ENV" />
              <el-option label="CUSTOM（使用下方自定义代理地址）" value="CUSTOM" />
              <el-option label="DIRECT（强制全模块直连）" value="DIRECT" />
            </el-select>
          </el-form-item>
          <el-form-item label="默认连接超时 (秒)">
            <el-input-number v-model="proxyForm.connectTimeoutSec" :min="2" :max="60" style="width: 100%" />
          </el-form-item>
        </div>
        <el-form-item v-if="proxyForm.mode === 'CUSTOM'" label="主代理地址 (Proxy URL)">
          <el-input v-model="proxyForm.proxyUrl" placeholder="http://127.0.0.1:7897" />
        </el-form-item>
        <el-form-item v-if="proxyForm.mode !== 'DIRECT'" label="多代理备选节点池 (Proxy Pool，每行一个，主节点故障自动顺延切换)">
          <el-input
            v-model="proxyForm.proxyPoolText"
            type="textarea"
            :rows="3"
            class="mono"
            placeholder="http://127.0.0.1:7897&#10;http://127.0.0.1:7898&#10;http://127.0.0.1:10809"
          />
        </el-form-item>
        <div v-if="proxyForm.mode !== 'DIRECT'" class="form-row-2" style="margin-bottom: 10px">
          <el-switch
            v-model="proxyForm.autoFailoverProxy"
            size="small"
            active-text="代理故障自动切节点池"
            inactive-text="固定单代理"
          />
          <el-switch
            v-model="proxyForm.fallbackDirectOnProxyFailure"
            size="small"
            active-text="全代理失效时尝试直连"
            inactive-text="全代理失效即报错"
          />
        </div>
        <el-form-item label="直连白名单 NO_PROXY（逗号分隔，自动始终放行 localhost / 127.0.0.1 及国内源）">
          <el-input v-model="proxyForm.noProxyText" placeholder="localhost, 127.0.0.1, ::1, eastmoney.com, sina.com.cn" />
        </el-form-item>
        <el-form-item label="网络连通性探测目标 URL">
          <el-input v-model="proxyForm.testUrl" />
        </el-form-item>
        <div style="display: flex; gap: 10px">
          <el-button type="primary" :loading="savingProxy" @click="$emit('save')">保存并热生效（全模块共享）</el-button>
          <el-button type="success" plain :loading="testingProxy" @click="$emit('test')">测试代理连通性</el-button>
        </div>
      </el-form>

      <div class="proxy-info-card">
        <div class="proxy-info-title">当前运行时网络状态</div>
        <el-descriptions :column="1" border size="small">
          <el-descriptions-item label="生效模式">
            <el-tag size="small" effect="dark">{{ proxyOverview?.mode || 'ENV' }}</el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="当前生效代理">
            <code class="mono">{{ proxyOverview?.effectiveProxyUrl || '(DIRECT 直连)' }}</code>
          </el-descriptions-item>
          <el-descriptions-item label="容器环境变量">
            <code class="mono">{{ proxyOverview?.envHttpProxy || '(未设置)' }}</code>
          </el-descriptions-item>
          <el-descriptions-item label="代理节点池状态">
            <template v-if="proxyOverview?.poolStatus?.length">
              <div v-for="(node, idx) in proxyOverview.poolStatus" :key="idx" style="display: flex; align-items: center; gap: 6px; margin-bottom: 4px">
                <el-tag size="small" :type="node.healthy ? 'success' : 'danger'" effect="dark">
                  {{ node.active ? '当前' : (node.healthy ? '备用' : '异常') }}
                </el-tag>
                <code class="mono" style="font-size: 11px">{{ node.url }}</code>
                <span v-if="node.lastLatencyMs != null" class="mono" style="font-size: 11px; color: var(--text-tertiary)">{{ node.lastLatencyMs }}ms</span>
              </div>
            </template>
            <span v-else class="sub-desc">未配置多节点池（国内源与本机 MT5 自动直连）</span>
          </el-descriptions-item>
          <el-descriptions-item label="最近探测结果">
            <template v-if="proxyOverview?.lastTest">
              <el-tag size="small" effect="dark" :type="proxyOverview.lastTest.ok ? 'success' : 'danger'">
                {{ proxyOverview.lastTest.ok ? '连通正常' : '连接异常' }}
              </el-tag>
              <span class="mono" style="margin-left: 6px">{{ proxyOverview.lastTest.latencyMs }}ms</span>
              <div class="sub-desc">{{ proxyOverview.lastTest.message }}</div>
            </template>
            <span v-else class="sub-desc">尚未探测</span>
          </el-descriptions-item>
        </el-descriptions>
        <div class="sub-desc" style="margin-top: 10px">
          修改代理模式后，K 线适配器、跨资产宏观源、财经日历源及 Webhook 推送客户端将立即共享新配置生效，无需重启 Docker 容器。
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import type { ProxyFormState, ProxyOverview } from './types';

defineProps<{
  proxyForm: ProxyFormState;
  proxyOverview?: ProxyOverview | null;
  savingProxy: boolean;
  testingProxy: boolean;
}>();

defineEmits<{
  save: [];
  test: [];
}>();
</script>

<style scoped>
.tab-body { display: flex; flex-direction: column; gap: 12px; }
.form-row-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
.proxy-grid { display: grid; grid-template-columns: 1.3fr 1fr; gap: 16px; align-items: start; }
.proxy-info-card {
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-radius: 12px;
  padding: 13px 15px;
}
.proxy-info-title { font-size: 13px; font-weight: 600; color: var(--text-primary); margin-bottom: 10px; }
.sub-desc { font-size: 11px; color: var(--text-secondary); margin-top: 2px; }
@media (max-width: 960px) {
  .proxy-grid { grid-template-columns: 1fr; }
}
</style>
