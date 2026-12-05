<script setup lang="ts">
// Left side of the field zone (US-48): the dataset's visible fields, grouped by role, with a
// search box. Each field can be dragged into a zone, or added through its menu (keyboard, E2E).
import { computed, ref } from 'vue'
import { ElButton, ElDropdown, ElDropdownItem, ElDropdownMenu, ElInput } from 'element-plus'
import type { DatasetField } from '../../api/types'
import {
  DATA_TYPE_ICONS,
  DATA_TYPE_LABELS,
  DEFAULT_ZONES,
  DRAG_MIME,
  fieldGroups,
  type ZoneDef,
  type ZoneKey,
} from './fieldZoneState'

const props = withDefaults(
  defineProps<{
    fields: readonly DatasetField[]
    /** The zones the field menu offers ("添加到…"). */
    zones?: readonly ZoneDef[]
    readonly?: boolean
  }>(),
  { zones: () => DEFAULT_ZONES, readonly: false },
)

const emit = defineEmits<{
  add: [fieldId: number, zone: ZoneKey]
  dragstart: [fieldId: number]
  dragend: []
}>()

const query = ref('')

const sections = computed(() => {
  const groups = fieldGroups(props.fields, query.value)
  return [
    { key: 'dimensions', label: '维度', fields: groups.dimensions },
    { key: 'measures', label: '度量', fields: groups.measures },
  ] as const
})

function onDragStart(event: DragEvent, field: DatasetField): void {
  if (props.readonly) return
  if (event.dataTransfer) {
    event.dataTransfer.setData(DRAG_MIME, String(field.id))
    event.dataTransfer.effectAllowed = 'copyMove'
  }
  emit('dragstart', field.id)
}

function onCommand(field: DatasetField, zone: ZoneKey): void {
  if (props.readonly) return
  emit('add', field.id, zone)
}
</script>

<template>
  <div
    class="field-panel"
    data-test="field-panel"
  >
    <el-input
      v-model="query"
      class="field-panel__search"
      clearable
      placeholder="搜索字段"
      aria-label="搜索字段"
      data-test="field-search"
    />
    <section
      v-for="section in sections"
      :key="section.key"
      class="field-panel__group"
      :data-test="`field-group-${section.key}`"
    >
      <h4 class="field-panel__title">
        {{ section.label }}
      </h4>
      <ul class="field-panel__list">
        <li
          v-for="field in section.fields"
          :key="field.id"
          class="field-panel__field"
          :draggable="!readonly"
          data-test="field-item"
          :data-field-id="field.id"
          @dragstart="onDragStart($event, field)"
          @dragend="emit('dragend')"
        >
          <span
            class="field-panel__type"
            :class="`field-panel__type--${section.key}`"
            :title="DATA_TYPE_LABELS[field.dataType]"
            :aria-label="DATA_TYPE_LABELS[field.dataType]"
            role="img"
            data-test="field-type"
          >{{ DATA_TYPE_ICONS[field.dataType] }}</span>
          <span
            class="field-panel__name"
            :title="field.description ?? field.displayName"
            data-test="field-name"
          >{{ field.displayName }}</span>
          <el-dropdown
            v-if="!readonly"
            trigger="click"
            @command="(zone: ZoneKey) => onCommand(field, zone)"
          >
            <el-button
              link
              size="small"
              class="field-panel__menu"
              :aria-label="`${field.displayName}：添加到…`"
              data-test="field-menu"
              :data-field-id="field.id"
            >
              ⋯
            </el-button>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item
                  v-for="zone in zones"
                  :key="zone.key"
                  :command="zone.key"
                  :data-test="`add-to-${zone.key}`"
                  :data-field-id="field.id"
                >
                  添加到{{ zone.label }}
                </el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </li>
      </ul>
      <p
        v-if="section.fields.length === 0"
        class="field-panel__empty"
        data-test="field-group-empty"
      >
        {{ query.trim() ? '没有匹配的字段' : '没有字段' }}
      </p>
    </section>
  </div>
</template>

<style scoped>
.field-panel {
  display: flex;
  flex-direction: column;
  gap: 8px;
  min-width: 0;
}

.field-panel__title {
  margin: 8px 0 4px;
  font-size: 13px;
  color: var(--el-text-color-secondary);
}

.field-panel__list {
  margin: 0;
  padding: 0;
  list-style: none;
}

.field-panel__field {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 4px 6px;
  border-radius: 4px;
  cursor: grab;
}

.field-panel__field:hover {
  background: var(--el-fill-color-light);
}

.field-panel__type {
  flex: none;
  min-width: 28px;
  padding: 0 2px;
  border-radius: 3px;
  font-size: 11px;
  line-height: 18px;
  text-align: center;
  color: var(--el-color-primary);
  background: var(--el-color-primary-light-9);
}

.field-panel__type--measures {
  color: var(--el-color-success);
  background: var(--el-color-success-light-9);
}

.field-panel__name {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.field-panel__empty {
  margin: 4px 6px;
  font-size: 12px;
  color: var(--el-text-color-placeholder);
}
</style>
