<template>
  <el-dialog
    :model-value="modelValue"
    title="配置常用菜单"
    width="min(760px, 94vw)"
    class="fav-dialog"
    destroy-on-close
    @update:model-value="emit('update:modelValue', $event)"
    @open="initDraft"
  >
    <div class="fav-dialog-grid">
      <!-- LEFT: ALL MENU CATALOG -->
      <section class="fav-pane">
        <div class="fav-pane-hdr">
          <span class="fav-pane-title">全部功能菜单目录</span>
          <span class="fav-pane-sub">已排除工作台总览</span>
        </div>

        <el-input
          v-model="searchQuery"
          size="small"
          clearable
          placeholder="搜索菜单名、业务域或关键词..."
          prefix-icon="Search"
          class="fav-search"
        />

        <div class="fav-catalog-scroll">
          <el-empty
            v-if="filteredCatalog.length === 0"
            description="未找到匹配的菜单"
            :image-size="56"
          />

          <div
            v-for="domain in filteredCatalog"
            :key="domain.key"
            class="fav-domain-block"
          >
            <div class="fav-domain-hdr">
              <el-icon><component :is="domain.icon" /></el-icon>
              <span>{{ domain.label }}</span>
            </div>

            <div v-if="domain.children.length" class="fav-leaf-list">
              <label
                v-for="leaf in domain.children"
                :key="leaf.key"
                class="fav-leaf-row"
                :class="{
                  selected: draftKeySet.has(leaf.key),
                  disabled: !draftKeySet.has(leaf.key) && isLimitReached
                }"
              >
                <el-checkbox
                  :model-value="draftKeySet.has(leaf.key)"
                  :disabled="!draftKeySet.has(leaf.key) && isLimitReached"
                  @change="(checked: unknown) => toggleLeaf(leaf.key, Boolean(checked))"
                />
                <el-icon class="fav-leaf-icon"><component :is="leaf.icon" /></el-icon>
                <span class="fav-leaf-label">{{ leaf.label }}</span>
              </label>
            </div>

            <div
              v-for="branch in domain.branches"
              :key="branch.key"
              class="fav-branch-block"
            >
              <div class="fav-branch-hdr">{{ branch.label }}</div>
              <div class="fav-leaf-list">
                <label
                  v-for="leaf in branch.children"
                  :key="leaf.key"
                  class="fav-leaf-row"
                  :class="{
                    selected: draftKeySet.has(leaf.key),
                    disabled: !draftKeySet.has(leaf.key) && isLimitReached
                  }"
                >
                  <el-checkbox
                    :model-value="draftKeySet.has(leaf.key)"
                    :disabled="!draftKeySet.has(leaf.key) && isLimitReached"
                    @change="(checked: unknown) => toggleLeaf(leaf.key, Boolean(checked))"
                  />
                  <el-icon class="fav-leaf-icon"><component :is="leaf.icon" /></el-icon>
                  <span class="fav-leaf-label">{{ leaf.label }}</span>
                </label>
              </div>
            </div>
          </div>
        </div>
      </section>

      <!-- RIGHT: ORDERED SELECTED FAVORITES -->
      <section class="fav-pane">
        <div class="fav-pane-hdr">
          <div class="fav-selected-meta">
            <span class="fav-pane-title">已选常用列表</span>
            <span
              class="fav-count-pill mono"
              :class="{ full: isLimitReached }"
            >
              {{ draftKeys.length }} / {{ MAX_FAVORITE_MENUS }}
            </span>
          </div>
          <div class="fav-pane-actions">
            <el-button link type="primary" size="small" @click="restoreDefaults">
              恢复推荐默认
            </el-button>
            <el-button
              link
              type="danger"
              size="small"
              :disabled="draftKeys.length === 0"
              @click="clearDraft"
            >
              清空
            </el-button>
          </div>
        </div>

        <div class="fav-drag-hint">支持拖拽排序或使用右侧上下按钮调整展示顺序</div>

        <div class="fav-selected-scroll">
          <el-empty
            v-if="selectedItems.length === 0"
            description="暂未选择常用菜单，请从左侧勾选"
            :image-size="56"
          />

          <div
            v-for="(item, idx) in selectedItems"
            :key="item.key"
            class="fav-selected-row"
            :class="{
              dragging: dragFromIdx === idx,
              'drag-over': dragOverIdx === idx && dragFromIdx !== idx
            }"
            draggable="true"
            @dragstart="onDragStart(idx, $event)"
            @dragover.prevent="onDragOver(idx)"
            @drop.prevent="onDrop(idx)"
            @dragend="onDragEnd"
          >
            <el-icon class="fav-drag-handle" title="拖拽调整顺序"><Rank /></el-icon>
            <span class="fav-order-idx mono">{{ idx + 1 }}</span>
            <el-icon class="fav-item-icon"><component :is="item.icon" /></el-icon>
            <div class="fav-item-info">
              <div class="fav-item-name">{{ item.label }}</div>
              <div class="fav-item-domain">{{ item.domainLabel }}</div>
            </div>
            <div class="fav-item-ops">
              <button
                type="button"
                class="fav-op-btn"
                title="上移"
                :disabled="idx === 0"
                @click="moveDraft(idx, idx - 1)"
              >
                <el-icon><ArrowUp /></el-icon>
              </button>
              <button
                type="button"
                class="fav-op-btn"
                title="下移"
                :disabled="idx === selectedItems.length - 1"
                @click="moveDraft(idx, idx + 1)"
              >
                <el-icon><ArrowDown /></el-icon>
              </button>
              <button
                type="button"
                class="fav-op-btn danger"
                title="移除"
                @click="removeDraft(item.key)"
              >
                <el-icon><Close /></el-icon>
              </button>
            </div>
          </div>
        </div>
      </section>
    </div>

    <template #footer>
      <div class="fav-dialog-footer">
        <span class="fav-sync-note">
          保存后写入 <code>config/ui-preferences.yaml</code> 并跨浏览器同步
        </span>
        <div class="fav-footer-btns">
          <el-button @click="emit('update:modelValue', false)">取消</el-button>
          <el-button
            type="primary"
            :loading="favoriteStore.saving"
            @click="handleSave"
          >
            保存配置
          </el-button>
        </div>
      </div>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue';
import { ElMessage } from 'element-plus';
import {
  ADMIN_MENU_TREE,
  flattenMenuLeaves,
  type FlattenedMenuItem,
  type MenuBranch,
  type MenuLeaf,
} from '@/config/adminMenu';
import {
  DEFAULT_FAVORITE_MENU_KEYS,
  MAX_FAVORITE_MENUS,
  sanitizeFavoriteKeys,
  useFavoriteMenuStore,
} from '@/stores/favoriteMenuStore';

interface CatalogDomain {
  key: string;
  label: string;
  icon: string;
  children: MenuLeaf[];
  branches: MenuBranch[];
}

defineProps<{ modelValue: boolean }>();
const emit = defineEmits<{ (e: 'update:modelValue', v: boolean): void }>();

const favoriteStore = useFavoriteMenuStore();
const searchQuery = ref('');
const draftKeys = ref<string[]>([]);
const dragFromIdx = ref<number | null>(null);
const dragOverIdx = ref<number | null>(null);

const leafLookup = new Map<string, FlattenedMenuItem>(
  flattenMenuLeaves().map((leaf) => [leaf.key, leaf])
);

const directLeaves: MenuLeaf[] = ADMIN_MENU_TREE
  .filter((domain) => domain.leaf && !domain.leaf.pinned && domain.leaf.key !== '/dashboard')
  .map((domain) => domain.leaf!);

const baseCatalog: CatalogDomain[] = [
  ...(directLeaves.length > 0
    ? [{
        key: 'domain-direct',
        label: '一级直达',
        icon: 'Compass',
        children: directLeaves,
        branches: [],
      }]
    : []),
  ...ADMIN_MENU_TREE
    .filter((domain) => !domain.leaf && ((domain.children?.length || 0) > 0 || (domain.branches?.length || 0) > 0))
    .map((domain) => ({
      key: domain.key,
      label: domain.label,
      icon: domain.icon,
      children: domain.children || [],
      branches: domain.branches || [],
    })),
];

const draftKeySet = computed(() => new Set(draftKeys.value));
const isLimitReached = computed(() => draftKeys.value.length >= MAX_FAVORITE_MENUS);

const filteredCatalog = computed<CatalogDomain[]>(() => {
  const q = searchQuery.value.trim().toLowerCase();
  if (!q) return baseCatalog;
  const tokens = q.split(/\s+/).filter(Boolean);
  const out: CatalogDomain[] = [];
  for (const domain of baseCatalog) {
    const directChildren = domain.children.filter((leaf) => {
      const hay = `${domain.label} ${leaf.label} ${leaf.path} ${(leaf.keywords || []).join(' ')}`.toLowerCase();
      return tokens.every((tk) => hay.includes(tk));
    });
    const branches = domain.branches
      .map((branch) => {
        const children = branch.children.filter((leaf) => {
          const hay = `${domain.label} ${branch.label} ${leaf.label} ${leaf.path} ${(leaf.keywords || []).join(' ')}`.toLowerCase();
          return tokens.every((tk) => hay.includes(tk));
        });
        return children.length ? { ...branch, children } : null;
      })
      .filter((b): b is MenuBranch => Boolean(b));
    if (directChildren.length || branches.length) {
      out.push({ ...domain, children: directChildren, branches });
    }
  }
  return out;
});

const selectedItems = computed<FlattenedMenuItem[]>(() =>
  draftKeys.value
    .map((key) => leafLookup.get(key))
    .filter((item): item is FlattenedMenuItem => Boolean(item))
);

function initDraft() {
  searchQuery.value = '';
  dragFromIdx.value = null;
  dragOverIdx.value = null;
  draftKeys.value = [...favoriteStore.favoriteKeys];
}

function toggleLeaf(key: string, checked: boolean) {
  if (checked) {
    if (draftKeySet.value.has(key)) return;
    if (draftKeys.value.length >= MAX_FAVORITE_MENUS) {
      ElMessage.warning(`常用菜单最多支持 ${MAX_FAVORITE_MENUS} 项`);
      return;
    }
    draftKeys.value = [...draftKeys.value, key];
  } else {
    draftKeys.value = draftKeys.value.filter((k) => k !== key);
  }
}

function removeDraft(key: string) {
  draftKeys.value = draftKeys.value.filter((k) => k !== key);
}

function moveDraft(from: number, to: number) {
  if (from < 0 || to < 0 || from >= draftKeys.value.length || to >= draftKeys.value.length || from === to) {
    return;
  }
  const next = [...draftKeys.value];
  const [moved] = next.splice(from, 1);
  next.splice(to, 0, moved);
  draftKeys.value = next;
}

function restoreDefaults() {
  draftKeys.value = sanitizeFavoriteKeys(DEFAULT_FAVORITE_MENU_KEYS);
}

function clearDraft() {
  draftKeys.value = [];
}

function onDragStart(idx: number, ev: DragEvent) {
  dragFromIdx.value = idx;
  dragOverIdx.value = idx;
  if (ev.dataTransfer) {
    ev.dataTransfer.effectAllowed = 'move';
    ev.dataTransfer.setData('text/plain', String(idx));
  }
}

function onDragOver(idx: number) {
  if (dragFromIdx.value === null) return;
  dragOverIdx.value = idx;
}

function onDrop(targetIdx: number) {
  if (dragFromIdx.value !== null && dragFromIdx.value !== targetIdx) {
    moveDraft(dragFromIdx.value, targetIdx);
  }
  onDragEnd();
}

function onDragEnd() {
  dragFromIdx.value = null;
  dragOverIdx.value = null;
}

async function handleSave() {
  const res = await favoriteStore.saveFavorites(draftKeys.value);
  if (res.savedToServer) {
    ElMessage.success('常用菜单已保存并同步至后端 YAML 配置');
  } else {
    ElMessage.warning(`已保存至本机缓存，但同步后端失败: ${res.error || '请检查服务状态'}`);
  }
  emit('update:modelValue', false);
}
</script>

<style scoped>
.fav-dialog-grid {
  display: grid;
  grid-template-columns: 1.08fr 0.92fr;
  gap: 14px;
  min-height: 410px;
}

.fav-pane {
  display: flex;
  flex-direction: column;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-radius: 12px;
  padding: 12px;
  min-width: 0;
  height: 440px;
}

.fav-pane-hdr {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 8px;
}

.fav-pane-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--text-primary);
}

.fav-pane-sub {
  font-size: 11px;
  color: var(--text-tertiary);
}

.fav-selected-meta {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}

.fav-count-pill {
  font-size: 11px;
  font-weight: 600;
  padding: 1px 7px;
  border-radius: 999px;
  background: var(--tint-blue);
  color: var(--apple-blue);
}

.fav-count-pill.full {
  background: var(--tint-orange);
  color: var(--apple-orange);
}

.fav-pane-actions {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.fav-search {
  margin-bottom: 10px;
}

.fav-drag-hint {
  font-size: 11px;
  color: var(--text-tertiary);
  margin-bottom: 8px;
}

.fav-catalog-scroll,
.fav-selected-scroll {
  flex: 1;
  overflow-y: auto;
  padding-right: 4px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.fav-domain-block {
  background: var(--bg-card);
  border: 1px solid var(--border-hairline);
  border-radius: 10px;
  padding: 8px 10px;
}

.fav-domain-hdr {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  font-weight: 700;
  color: var(--text-primary);
  margin-bottom: 6px;
}

.fav-branch-block + .fav-branch-block {
  margin-top: 8px;
  padding-top: 6px;
  border-top: 1px dashed var(--border-hairline);
}

.fav-branch-hdr {
  font-size: 11px;
  font-weight: 600;
  color: var(--text-tertiary);
  margin-bottom: 4px;
}

.fav-leaf-list {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.fav-leaf-row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 4px 6px;
  border-radius: 7px;
  cursor: pointer;
  transition: background-color 0.12s ease;
}

.fav-leaf-row:hover {
  background: var(--bg-hover);
}

.fav-leaf-row.selected {
  background: var(--bg-active);
}

.fav-leaf-row.disabled {
  opacity: 0.52;
  cursor: not-allowed;
}

.fav-leaf-icon {
  font-size: 13.5px;
  color: var(--text-secondary);
  flex-shrink: 0;
}

.fav-leaf-row.selected .fav-leaf-icon {
  color: var(--apple-blue);
}

.fav-leaf-label {
  font-size: 12.5px;
  color: var(--text-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.fav-selected-row {
  display: flex;
  align-items: center;
  gap: 7px;
  padding: 7px 8px;
  border-radius: 9px;
  background: var(--bg-card);
  border: 1px solid var(--border-hairline);
  cursor: grab;
  transition: border-color 0.12s ease, background-color 0.12s ease, opacity 0.12s ease;
}

.fav-selected-row:hover {
  border-color: var(--border-strong);
}

.fav-selected-row.dragging {
  opacity: 0.45;
}

.fav-selected-row.drag-over {
  border-color: var(--apple-blue);
  background: var(--bg-active);
}

.fav-drag-handle {
  color: var(--text-tertiary);
  font-size: 13px;
  flex-shrink: 0;
}

.fav-order-idx {
  width: 18px;
  height: 18px;
  border-radius: 5px;
  background: var(--bg-subtle);
  color: var(--text-secondary);
  font-size: 10.5px;
  font-weight: 600;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}

.fav-item-icon {
  font-size: 14px;
  color: var(--apple-blue);
  flex-shrink: 0;
}

.fav-item-info {
  flex: 1;
  min-width: 0;
}

.fav-item-name {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.fav-item-domain {
  font-size: 10.5px;
  color: var(--text-tertiary);
  margin-top: 1px;
}

.fav-item-ops {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  flex-shrink: 0;
}

.fav-op-btn {
  width: 24px;
  height: 24px;
  border-radius: 6px;
  border: 1px solid var(--border-hairline);
  background: var(--bg-subtle);
  color: var(--text-secondary);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  font-size: 12px;
  transition: background-color 0.12s ease, color 0.12s ease, border-color 0.12s ease;
}

.fav-op-btn:hover:not(:disabled) {
  background: var(--bg-hover);
  color: var(--text-primary);
  border-color: var(--border-strong);
}

.fav-op-btn.danger:hover:not(:disabled) {
  background: var(--tint-red);
  color: var(--apple-red);
  border-color: var(--tint-red-border);
}

.fav-op-btn:disabled {
  opacity: 0.35;
  cursor: not-allowed;
}

.fav-dialog-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.fav-sync-note {
  font-size: 11.5px;
  color: var(--text-tertiary);
}

.fav-sync-note code {
  font-family: "SF Mono", ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-size: 11px;
  color: var(--text-secondary);
}

.fav-footer-btns {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}

@media (max-width: 680px) {
  .fav-dialog-grid {
    grid-template-columns: 1fr;
  }
  .fav-pane {
    height: 320px;
  }
}
</style>
