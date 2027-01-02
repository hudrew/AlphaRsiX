<template>
  <div class="aside-clock mono">{{ displayText }}</div>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue';

const props = defineProps<{ overrideText?: string }>();

const nowText = ref('--:--:-- UTC');
let timer: number | null = null;

function tick() {
  if (typeof document !== 'undefined' && document.visibilityState === 'hidden') return;
  nowText.value = new Date().toISOString().slice(11, 19) + ' UTC';
}

const displayText = computed(() => props.overrideText ?? nowText.value);

onMounted(() => {
  if (props.overrideText !== undefined) return;
  tick();
  timer = window.setInterval(tick, 1000);
});

onUnmounted(() => {
  if (timer !== null) {
    window.clearInterval(timer);
    timer = null;
  }
});
</script>

<style scoped>
.aside-clock {
  font-size: 11px;
  color: var(--text-tertiary);
  padding-left: 16px;
}
</style>
