<script setup lang="ts">
// What of an uploaded Excel file was not imported, or was written differently (#678). The sentences are the backend's,
// shown as text whatever their `code`: it may send new ones.
import { ElAlert } from 'element-plus'
import type { ReportImportNotice } from '../api/types'

defineProps<{ notices: readonly ReportImportNotice[] }>()
const emit = defineEmits<{ close: [] }>()
</script>

<template>
  <el-alert
    type="warning"
    show-icon
    title="表样已导入，和 Excel 里有这些不同"
    data-test="import-notices"
    @close="emit('close')"
  >
    <ul class="import-notices">
      <li
        v-for="(notice, i) in notices"
        :key="i"
        data-test="import-notice"
      >
        {{ notice.message }}
      </li>
    </ul>
  </el-alert>
</template>

<style scoped>
.import-notices {
  margin: 4px 0 0;
  padding-left: 18px;
  font-size: 13px;
  line-height: 1.6;
}
</style>
