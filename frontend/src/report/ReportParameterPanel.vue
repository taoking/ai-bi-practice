<script setup lang="ts">
// Parameter list of the report designer (PRD US-96, 架构 §3.7, #565). Removing a parameter that filters or
// text cells refer to asks first, because those references go with it.
import { computed } from 'vue'
import { ElButton, ElMessageBox } from 'element-plus'
import type { Dataset, ReportParameter, ReportTemplate } from '../api/types'
import { parametersOf, parameterUsage, type ParameterPatch } from './parameterOps'
import { MAX_PARAMETERS } from './parameterValues'
import type { ReportViewError } from './renderError'
import ReportParameterEditor from './ReportParameterEditor.vue'

const props = withDefaults(
  defineProps<{
    template: ReportTemplate
    readonly: boolean
    datasetsById: ReadonlyMap<number, Dataset>
    datasetLoadingIds: ReadonlySet<number>
    datasetNotGrantedIds: ReadonlySet<number>
    datasetErrors: ReadonlyMap<number, ReportViewError>
    /** Changes when another report is opened, so that half-made choices are not carried over. */
    sessionKey?: string | number
  }>(),
  { sessionKey: '' },
)

const emit = defineEmits<{
  add: []
  update: [parameterId: string, patch: ParameterPatch]
  remove: [parameterId: string]
  'load-dataset': [datasetId: number, force: boolean]
}>()

const parameters = computed(() => parametersOf(props.template))

async function onRemove(param: ReportParameter): Promise<void> {
  if (props.readonly) return
  const usage = parameterUsage(props.template, param.id, (id) => props.datasetsById.get(id)?.fields)
  const effects: string[] = []
  if (usage.filters.length > 0) {
    effects.push(`删除引用它的 ${usage.filters.length} 条筛选条件（${usage.filters.join('、')}），报表会取到更多数据`)
  }
  if (usage.cells.length > 0) effects.push(`从格子 ${usage.cells.join('、')} 的文字里移除它`)
  if (effects.length > 0) {
    try {
      await ElMessageBox.confirm(
        `参数「${param.name}」正在使用。删除它会同时${effects.join('；并')}。确定删除吗？`,
        '删除参数',
        { confirmButtonText: '确定删除', cancelButtonText: '取消', type: 'warning' },
      )
    } catch {
      return
    }
  }
  emit('remove', param.id)
}
</script>

<template>
  <section
    class="param-panel"
    data-test="parameter-panel"
  >
    <div class="param-panel__head">
      <h2 class="param-panel__title">
        报表参数
      </h2>
      <span class="param-panel__limit">{{ parameters.length }} / {{ MAX_PARAMETERS }}</span>
    </div>
    <p
      v-if="parameters.length === 0"
      class="param-panel__hint"
      data-test="parameter-empty"
    >
      参数让查看报表的人自己选条件，例如月份、区域。添加后，在「数据来源」的筛选条件里引用它才会影响取数。
    </p>
    <ul
      v-else
      class="param-panel__list"
    >
      <report-parameter-editor
        v-for="param in parameters"
        :key="`${sessionKey}:${param.id}`"
        :parameter="param"
        :parameters="parameters"
        :readonly="readonly"
        :datasets-by-id="datasetsById"
        :dataset-loading-ids="datasetLoadingIds"
        :dataset-not-granted-ids="datasetNotGrantedIds"
        :dataset-errors="datasetErrors"
        @update="(patch) => emit('update', param.id, patch)"
        @remove="onRemove(param)"
        @load-dataset="(id, force) => emit('load-dataset', id, force)"
      />
    </ul>
    <div>
      <el-button
        type="primary"
        plain
        size="small"
        :disabled="readonly || parameters.length >= MAX_PARAMETERS"
        data-test="add-parameter"
        @click="emit('add')"
      >
        添加参数
      </el-button>
    </div>
  </section>
</template>

<style scoped>
.param-panel {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 12px 14px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
  background: var(--el-fill-color-blank);
}

.param-panel__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.param-panel__title {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
}

.param-panel__limit {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.param-panel__hint {
  margin: 0;
  font-size: 12px;
  line-height: 1.5;
  color: var(--el-text-color-secondary);
}

.param-panel__list {
  display: flex;
  flex-direction: column;
  gap: 8px;
  margin: 0;
  padding: 0;
  list-style: none;
}
</style>
