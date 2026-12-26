<script setup lang="ts">
// Deletion & field reference protection dialog (PRD US-72, 架构 §3.3 step 8). Mounted once in
// App.vue; opened via `ui.openReferences(...)` from resource delete entry points or automatically
// by `handleApiError` for unhandled `RESOURCE_IN_USE` / `DATASET_FIELD_IN_USE` responses.
import { computed, onScopeDispose } from 'vue'
import { useRouter } from 'vue-router'
import { ElButton, ElDialog, ElTag } from 'element-plus'
import type { ResourceRef } from '../../api/types'
import { useUiStore } from '../../stores/ui'
import { handleApiError, setReferencesHandler } from '../../utils/handleError'
import { RESOURCE_TYPE_LABELS, resourceRefPath } from '../../utils/references'

const ui = useUiStore()
const router = useRouter()

onScopeDispose(setReferencesHandler((err) => ui.openReferences(err)))

const state = computed(() => ui.references)
const totalCount = computed(() => {
  const s = state.value
  if (!s) return 0
  return Math.max(s.total, s.references.length)
})

function close(): void {
  ui.closeReferences()
}

function onVisibleChange(visible: boolean): void {
  if (!visible) close()
}

function openReference(refItem: ResourceRef): void {
  if (!refItem.accessible) return
  ui.closeReferences()
  void router.push(resourceRefPath(refItem))
}

async function runAction(): Promise<void> {
  const action = ui.references?.action
  ui.closeReferences()
  if (!action) return
  try {
    await action.run()
  } catch (e) {
    handleApiError(e)
  }
}
</script>

<template>
  <el-dialog
    :model-value="state !== null"
    :title="state?.title ?? '无法删除'"
    width="520px"
    append-to-body
    data-test="references-dialog"
    @update:model-value="onVisibleChange"
  >
    <template v-if="state">
      <p
        class="references-dialog__summary"
        data-test="references-summary"
      >
        {{ state.summary }}
      </p>

      <div
        v-if="state.fields && state.fields.length > 0"
        class="references-dialog__fields"
        data-test="references-fields"
      >
        <span class="references-dialog__fields-label">受影响的字段：</span>
        <el-tag
          v-for="field in state.fields"
          :key="field.fieldId"
          size="small"
          type="warning"
          data-test="affected-field"
        >
          {{ field.columnName }}
        </el-tag>
      </div>

      <template v-if="state.references.length > 0">
        <p
          class="references-dialog__total"
          data-test="references-total"
        >
          <template v-if="totalCount > state.references.length">
            共 {{ totalCount }} 项引用，以下显示前 {{ state.references.length }} 项：
          </template>
          <template v-else>
            共 {{ totalCount }} 项引用：
          </template>
        </p>
        <ul
          class="references-dialog__list"
          data-test="references-list"
        >
          <li
            v-for="refItem in state.references"
            :key="`${refItem.type}-${refItem.id}`"
            class="references-dialog__item"
            data-test="reference-item"
          >
            <el-tag
              size="small"
              type="info"
              class="references-dialog__type"
              data-test="reference-type"
            >
              {{ RESOURCE_TYPE_LABELS[refItem.type] }}
            </el-tag>
            <el-button
              v-if="refItem.accessible"
              link
              type="primary"
              class="references-dialog__link"
              data-test="reference-link"
              @click="openReference(refItem)"
            >
              {{ refItem.name }}
            </el-button>
            <span
              v-else
              class="references-dialog__masked"
              data-test="reference-masked"
            >{{ refItem.name }}</span>
            <span
              v-if="refItem.ownerName"
              class="references-dialog__owner"
              data-test="reference-owner"
            >{{ refItem.ownerName }}</span>
          </li>
        </ul>
      </template>

      <p
        v-else
        class="references-dialog__fallback"
        data-test="references-fallback"
      >
        <template v-if="state.total > 0">
          共有 {{ state.total }} 个引用方，暂未返回具体引用列表。
        </template>
        <template v-else>
          暂未返回具体引用列表，请先检查并清理相关引用后重试。
        </template>
      </p>

      <p
        v-if="state.hint"
        class="references-dialog__hint"
        data-test="references-hint"
      >
        {{ state.hint }}
      </p>
    </template>

    <template #footer>
      <template v-if="state?.action">
        <el-button
          data-test="references-close"
          @click="close"
        >
          关闭
        </el-button>
        <el-button
          :type="state.action.type ?? 'primary'"
          data-test="references-action"
          @click="runAction"
        >
          {{ state.action.label }}
        </el-button>
      </template>
      <el-button
        v-else
        type="primary"
        data-test="references-close"
        @click="close"
      >
        知道了
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.references-dialog__summary {
  margin: 0 0 12px;
  line-height: 1.6;
}

.references-dialog__fields {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  margin-bottom: 12px;
}

.references-dialog__fields-label {
  font-size: 13px;
  color: var(--el-text-color-secondary);
}

.references-dialog__total {
  margin: 0 0 8px;
  font-size: 13px;
  color: var(--el-text-color-secondary);
}

.references-dialog__list {
  max-height: 280px;
  margin: 0 0 12px;
  padding: 0;
  overflow-y: auto;
  list-style: none;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
}

.references-dialog__item {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 12px;
  border-bottom: 1px solid var(--el-border-color-lighter);
}

.references-dialog__item:last-child {
  border-bottom: none;
}

.references-dialog__type {
  flex: none;
}

.references-dialog__link {
  flex: 1;
  justify-content: flex-start;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
}

.references-dialog__masked {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--el-text-color-secondary);
}

.references-dialog__owner {
  flex: none;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.references-dialog__fallback {
  margin: 0 0 12px;
  padding: 10px 12px;
  font-size: 13px;
  color: var(--el-text-color-secondary);
  background: var(--el-fill-color-light);
  border-radius: 4px;
}

.references-dialog__hint {
  margin: 0;
  font-size: 13px;
  line-height: 1.6;
  color: var(--el-text-color-secondary);
}
</style>
