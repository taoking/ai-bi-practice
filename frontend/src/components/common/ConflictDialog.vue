<script setup lang="ts">
// Version-conflict dialog (PRD §2.7, US-73). Mounted once in App.vue; every 409
// `VERSION_CONFLICT` that reaches handleApiError opens it. Never overwrites automatically:
// "重新加载" runs the reload registered with useConflictReload, "取消" just closes.
import { onScopeDispose } from 'vue'
import { ElButton, ElDialog } from 'element-plus'
import { useUiStore } from '../../stores/ui'
import { handleApiError, setVersionConflictHandler } from '../../utils/handleError'

const ui = useUiStore()

onScopeDispose(setVersionConflictHandler((err) => ui.openConflict(err)))

function cancel(): void {
  ui.closeConflict()
}

async function reload(): Promise<void> {
  const current = ui.conflict
  ui.closeConflict()
  if (!current) return
  try {
    await current.reload()
  } catch (e) {
    handleApiError(e)
  }
}

function onVisibleChange(visible: boolean): void {
  if (!visible) cancel()
}
</script>

<template>
  <el-dialog
    :model-value="ui.conflict !== null"
    title="该内容已被其他人修改"
    width="440px"
    append-to-body
    :close-on-click-modal="false"
    data-test="conflict-dialog"
    @update:model-value="onVisibleChange"
  >
    <p class="conflict-dialog__text">
      在你编辑期间，其他人修改并保存了这条内容。为避免覆盖对方的修改，你的这次修改没有保存。
    </p>
    <p class="conflict-dialog__text">
      重新加载会显示最新内容，你的修改将丢失；取消则留在当前页，你填写的内容保持不变。
    </p>
    <template #footer>
      <el-button
        data-test="conflict-cancel"
        @click="cancel"
      >
        取消（留在当前页）
      </el-button>
      <el-button
        type="primary"
        data-test="conflict-reload"
        @click="reload"
      >
        重新加载（放弃我的修改）
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.conflict-dialog__text {
  margin: 0 0 8px;
  line-height: 1.6;
}
</style>
