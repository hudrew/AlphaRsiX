<template>
  <div class="admin-page-hdr">
    <div class="aph-left">
      <div class="aph-title-row">
        <el-icon v-if="icon" class="aph-icon"><component :is="icon" /></el-icon>
        <h2 class="aph-title">{{ title }}</h2>
        <slot name="tags" />
      </div>
      <div v-if="subtitle" class="aph-sub">{{ subtitle }}</div>
    </div>
    <div v-if="$slots.actions" class="aph-actions">
      <slot name="actions" />
    </div>
  </div>
</template>

<script setup lang="ts">
defineProps<{
  title: string;
  subtitle?: string;
  icon?: string;
}>();
</script>

<style scoped>
.admin-page-hdr {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 12px 16px;
  background: var(--bg-card);
  border: 1px solid var(--border-hairline);
  border-radius: var(--radius-card);
  box-shadow: var(--shadow-card);
}
.aph-left {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 0;
}
.aph-title-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.aph-icon {
  font-size: 16px;
  color: var(--apple-blue);
  flex-shrink: 0;
}
.aph-title {
  margin: 0;
  font-size: 15px;
  font-weight: 600;
  letter-spacing: -0.01em;
  color: var(--text-primary);
}
.aph-sub {
  font-size: 12px;
  color: var(--text-tertiary);
  line-height: 1.4;
}
.aph-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
</style>
