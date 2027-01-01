<script setup lang="ts">
// "查看 SQL" of a report (PRD US-94, 架构 §3.9, #674), shared by the designer (the template as it is on the page) and
// the view page (the saved report). The statements by source, in the order of the backend, and the alignment queries
// that are not among them. Text only, as in `ViewSqlDialog`. It stays as it is when the values behind it change.
import { computed } from 'vue'
import { ElAlert } from 'element-plus'
import type { ReportSql } from '../api/types'
import SqlDialogFrame from '../components/chart/SqlDialogFrame.vue'
import SqlStatement from '../components/chart/SqlStatement.vue'
import { DATASOURCE_TYPE_LABELS } from '../views/datasources/labels'
import { alignmentLines, reportSqlErrorDetails, sourcesOf } from './reportSql'

export interface ReportSqlRequest {
  /** Name of the report. */
  name?: string
  /** What it is generated from, e.g. "已保存的报表和参数栏当前的值". */
  basis: string
  load: (signal: AbortSignal) => Promise<ReportSql>
}

const props = defineProps<{ request: ReportSqlRequest | null }>()
const emit = defineEmits<{ close: [] }>()

const frameRequest = computed(() => props.request && { ...props.request, errorDetails: reportSqlErrorDetails })
</script>

<template>
  <sql-dialog-frame
    v-slot="{ result }"
    :request="frameRequest"
    @close="emit('close')"
  >
    <p
      class="report-sql__hint"
      data-test="report-sql-basis"
    >
      按{{ request?.basis }}生成，未执行，不是历史某次查询的语句。取值处为 <code>?</code>，实际绑定的值见各条语句的参数列表。
    </p>

    <el-alert
      v-if="result.alignments.length > 0"
      type="info"
      :closable="false"
      show-icon
      :title="`另有 ${result.alignments.length} 条对齐查询没有列出`"
      data-test="report-sql-alignments"
    >
      <ul class="report-sql__alignments">
        <li
          v-for="(line, i) in alignmentLines(result)"
          :key="i"
          data-test="report-sql-alignment"
        >
          {{ line }}
        </li>
      </ul>
      <p class="report-sql__note">
        对齐查询把这些来源的分组对上。它的内容取决于前面查询的结果，不执行就不知道，所以没有列出。执行时还可能有排序规则检查，也没有列出。
      </p>
    </el-alert>

    <p
      v-if="result.sources.length === 0"
      class="report-sql__hint"
      data-test="report-sql-no-sources"
    >
      这份报表没有数据来源，不取数。
    </p>

    <section
      v-for="({ source, statements }, s) in sourcesOf(result)"
      :key="source.sourceId"
      class="report-sql__source"
      :aria-label="`来源「${source.name}」`"
      data-test="report-sql-source"
    >
      <h3
        class="report-sql__source-name"
        data-test="report-sql-source-name"
      >
        来源「{{ source.name }}」
      </h3>
      <dl class="report-sql__meta">
        <div>
          <dt>数据源</dt>
          <dd data-test="report-sql-datasource">
            #{{ source.datasourceId }}（{{ DATASOURCE_TYPE_LABELS[source.datasourceType] }}）
          </dd>
        </div>
        <div>
          <dt>数据源时区</dt>
          <dd data-test="report-sql-timezone">
            {{ source.timezone }}
          </dd>
        </div>
      </dl>
      <p
        v-if="statements.length === 0"
        class="report-sql__hint"
        data-test="report-sql-unused"
      >
        没有格子用到，不取数。
      </p>
      <sql-statement
        v-for="(statement, i) in statements"
        :key="`${s}-${i}`"
        v-bind="statement.view"
        :level="4"
      >
        <template #meta>
          <div>
            <dt>对应格子</dt>
            <dd data-test="report-sql-cells">
              {{ statement.cells }}
            </dd>
          </div>
          <div>
            <dt>分组格</dt>
            <dd data-test="report-sql-groups">
              {{ statement.groups }}
            </dd>
          </div>
        </template>
      </sql-statement>
    </section>
  </sql-dialog-frame>
</template>

<style scoped>
.report-sql__hint,
.report-sql__note {
  margin: 0;
  font-size: 13px;
}

.report-sql__hint {
  color: var(--el-text-color-secondary);
}

.report-sql__alignments {
  margin: 4px 0;
  padding-left: 18px;
  font-size: 13px;
  overflow-wrap: anywhere;
}

.report-sql__source {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding-top: 14px;
  border-top: 2px solid var(--el-border-color);
}

.report-sql__source-name {
  margin: 0;
  font-size: 16px;
  overflow-wrap: anywhere;
}

.report-sql__meta {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 24px;
  margin: 0;
  font-size: 13px;
}

.report-sql__meta > div {
  display: flex;
  gap: 8px;
}

.report-sql__meta dt {
  color: var(--el-text-color-secondary);
}

.report-sql__meta dd {
  margin: 0;
}
</style>
