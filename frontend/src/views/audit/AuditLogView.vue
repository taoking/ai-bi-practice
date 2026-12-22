<script setup lang="ts">
// Audit log (PRD US-93, CR-005 §3.7; ADMIN only, the route guard checks the role). Read only.
// Targets may be deleted by now, so they are shown by name and never linked.
import { computed, shallowRef } from 'vue'
import { ElButton, ElDatePicker, ElOption, ElSelect, ElTableColumn } from 'element-plus'
import { listAuditLogs } from '../../api/endpoints/auditLogs'
import type { AuditLog } from '../../api/types'
import ResourceList from '../../components/common/ResourceList.vue'
import { useList } from '../../composables/useList'
import { EMPTY_CELL, formatDateTimeSeconds } from '../../utils/format'
import AuditLogDetails from './AuditLogDetails.vue'
import { hasFilters, toAuditQuery, type AuditFilters } from './auditFilters'
import { ACTION_LABELS, TARGET_TYPE_LABELS, actionLabel, actorLabel, targetLabel } from './auditLabels'

const filters = shallowRef<AuditFilters>({})
/** What the shown rows were filtered by; restored when a request fails, like page and sort in useList. */
let shown: AuditFilters = {}

const list = useList<AuditLog>({
  sort: { field: 'occurredAt', order: 'desc' },
  async fetch(params, signal) {
    const current = filters.value
    try {
      const page = await listAuditLogs({ ...params, ...toAuditQuery(current) }, signal)
      if (!signal.aborted) shown = current
      return page
    } catch (e) {
      if (!signal.aborted) filters.value = shown
      throw e
    }
  },
})

const filtered = computed(() => hasFilters(filters.value))

function setFilters(next: AuditFilters): void {
  filters.value = next
  list.setPage(1)
}

/** Cleared controls emit undefined (selects) or null (date picker). */
function patchFilters(patch: { [K in keyof AuditFilters]: AuditFilters[K] | null }): void {
  const next = { ...filters.value, ...patch }
  setFilters({
    days: next.days ?? undefined,
    action: next.action ?? undefined,
    targetType: next.targetType ?? undefined,
  })
}
</script>

<!-- el-table-column types `row` as a plain record, hence the `row as AuditLog` casts below. -->
<template>
  <section class="audit-log-view">
    <h2 class="audit-log-view__title">
      审计日志
    </h2>
    <div class="audit-log-view__filters">
      <el-date-picker
        class="audit-log-view__days"
        type="daterange"
        format="YYYY-MM-DD"
        value-format="YYYY-MM-DD"
        range-separator="至"
        start-placeholder="开始日期"
        end-placeholder="结束日期"
        :model-value="filters.days ? [...filters.days] : null"
        data-test="filter-days"
        @update:model-value="(days: [string, string] | null) => patchFilters({ days })"
      />
      <el-select
        class="audit-log-view__select"
        :model-value="filters.action"
        placeholder="全部动作"
        aria-label="动作"
        filterable
        clearable
        data-test="filter-action"
        @update:model-value="(action: AuditFilters['action']) => patchFilters({ action })"
      >
        <el-option
          v-for="(label, value) in ACTION_LABELS"
          :key="value"
          :value="value"
          :label="label"
        />
      </el-select>
      <el-select
        class="audit-log-view__select"
        :model-value="filters.targetType"
        placeholder="全部对象类型"
        aria-label="对象类型"
        clearable
        data-test="filter-target-type"
        @update:model-value="(targetType: AuditFilters['targetType']) => patchFilters({ targetType })"
      >
        <el-option
          v-for="(label, value) in TARGET_TYPE_LABELS"
          :key="value"
          :value="value"
          :label="label"
        />
      </el-select>
      <el-button
        v-if="filtered"
        data-test="filter-reset"
        @click="setFilters({})"
      >
        清除筛选
      </el-button>
    </div>

    <resource-list
      :list="list"
      resource-name="审计记录"
      search-placeholder="按操作者用户名或对象名称搜索"
      :filtered="filtered"
    >
      <el-table-column type="expand">
        <template #default="{ row }">
          <audit-log-details :log="row as AuditLog" />
        </template>
      </el-table-column>
      <el-table-column
        prop="occurredAt"
        label="时间"
        sortable="custom"
        :sort-orders="['descending', 'ascending']"
        width="180"
      >
        <template #default="{ row }">
          {{ formatDateTimeSeconds((row as AuditLog).occurredAt) }}
        </template>
      </el-table-column>
      <el-table-column
        label="操作者"
        min-width="160"
      >
        <template #default="{ row }">
          {{ actorLabel((row as AuditLog).actor) }}
        </template>
      </el-table-column>
      <el-table-column
        label="动作"
        min-width="150"
      >
        <template #default="{ row }">
          {{ actionLabel((row as AuditLog).action) }}
        </template>
      </el-table-column>
      <el-table-column
        label="对象"
        min-width="220"
      >
        <template #default="{ row }">
          {{ targetLabel((row as AuditLog).target) }}
        </template>
      </el-table-column>
      <el-table-column
        label="IP"
        min-width="140"
      >
        <template #default="{ row }">
          {{ (row as AuditLog).clientIp ?? EMPTY_CELL }}
        </template>
      </el-table-column>
    </resource-list>
  </section>
</template>

<style scoped>
.audit-log-view__title {
  margin: 0 0 16px;
  font-size: 20px;
}

.audit-log-view__filters {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  margin-bottom: 12px;
}

.audit-log-view__filters :deep(.audit-log-view__days) {
  flex: none;
  width: 280px;
}

.audit-log-view__select {
  width: 190px;
}
</style>
