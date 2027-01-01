<script setup lang="ts">
// One statement in the "查看 SQL" dialog (PRD US-94): row limit, fingerprint, SQL with its own copy
// button, and parameters. Everything is rendered as text. The `meta` slot adds entries before the
// row limit. `level` is the level of its first heading. Mount a new one for a new response: the copy state belongs to this SQL.
import { computed, ref } from 'vue'
import { ElButton } from 'element-plus'
import { copyText } from '../../utils/clipboard'
import { DATA_TYPE_LABELS } from '../../utils/format'
import type { SqlStatementView } from './sqlStatements'

const props = withDefaults(defineProps<SqlStatementView & { level?: 3 | 4 }>(), { title: undefined, level: 3 })

const copyState = ref<'idle' | 'copied' | 'failed'>('idle')
const titleHeading = computed(() => `h${props.level}`)
const heading = computed(() => `h${props.title ? props.level + 1 : props.level}`)
/** Tells the scroll areas of several statements apart for screen readers. */
const labelSuffix = computed(() => (props.title ? `：${props.title}` : ''))

async function copySql(): Promise<void> {
  copyState.value = (await copyText(props.sql)) ? 'copied' : 'failed'
}
</script>

<template>
  <div
    class="sql-statement"
    :class="{ 'sql-statement--titled': title }"
    data-test="view-sql-statement"
  >
    <component
      :is="titleHeading"
      v-if="title"
      class="sql-statement__title"
      data-test="view-sql-statement-title"
    >
      {{ title }}
    </component>

    <dl class="sql-statement__meta">
      <slot name="meta" />
      <div>
        <dt>行数上限</dt>
        <dd data-test="view-sql-limit">
          {{ limit }}（SQL 里的 LIMIT 多 1，{{ limitPurpose }}）
        </dd>
      </div>
      <div>
        <dt>SQL 指纹</dt>
        <dd data-test="view-sql-sha256">
          <code>{{ sqlSha256 }}</code>（不含参数值）
        </dd>
      </div>
    </dl>

    <section>
      <div class="sql-statement__section-head">
        <component :is="heading">
          SQL
        </component>
        <el-button
          size="small"
          :aria-label="title && copyState === 'idle' ? `复制 SQL${labelSuffix}` : undefined"
          data-test="view-sql-copy"
          @click="copySql"
        >
          {{ copyState === 'copied' ? '已复制' : copyState === 'failed' ? '复制失败，请手动选择' : '复制 SQL' }}
        </el-button>
      </div>
      <pre
        class="sql-statement__code"
        tabindex="0"
        :aria-label="`SQL${labelSuffix}`"
        data-test="view-sql-text"
      >{{ sql }}</pre>
    </section>

    <section>
      <div class="sql-statement__section-head">
        <component :is="heading">
          参数（{{ params.length }}）
        </component>
      </div>
      <p
        v-if="params.length === 0"
        class="sql-statement__hint"
        data-test="view-sql-no-params"
      >
        没有参数
      </p>
      <div
        v-else
        class="sql-statement__params"
        tabindex="0"
        role="region"
        :aria-label="`参数列表${labelSuffix}`"
      >
        <table data-test="view-sql-params">
          <thead>
            <tr>
              <th scope="col">
                序号
              </th>
              <th scope="col">
                类型
              </th>
              <th scope="col">
                值
              </th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="param in params"
              :key="param.index"
              data-test="view-sql-param"
            >
              <td>{{ param.index }}</td>
              <td>{{ DATA_TYPE_LABELS[param.type] }}</td>
              <td>
                <span
                  v-if="param.value === ''"
                  class="sql-statement__empty"
                >（空字符串）</span>
                <code v-else>{{ param.value }}</code>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </section>
  </div>
</template>

<style scoped>
.sql-statement {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.sql-statement--titled {
  padding-top: 14px;
  border-top: 1px solid var(--el-border-color-lighter);
}

.sql-statement__title {
  margin: 0;
  font-size: 15px;
}

.sql-statement__hint {
  margin: 0;
  font-size: 13px;
  color: var(--el-text-color-secondary);
}

.sql-statement__meta {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 24px;
  margin: 0;
  font-size: 13px;
}

/* Entries from the `meta` slot belong to the parent's scope, hence `:slotted`. */
.sql-statement__meta > div,
.sql-statement__meta > :slotted(div) {
  display: flex;
  gap: 8px;
}

.sql-statement__meta dt,
.sql-statement__meta :slotted(dt) {
  flex-shrink: 0;
  color: var(--el-text-color-secondary);
}

.sql-statement__meta dd,
.sql-statement__meta :slotted(dd) {
  margin: 0;
}

.sql-statement__section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 6px;
}

.sql-statement__section-head h3,
.sql-statement__section-head h4,
.sql-statement__section-head h5 {
  margin: 0;
  font-size: 14px;
}

.sql-statement__code {
  max-height: 36vh;
  margin: 0;
  padding: 10px 12px;
  overflow: auto;
  font-size: 13px;
  line-height: 1.6;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  background: var(--el-fill-color-light);
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
}

.sql-statement__params {
  max-height: 24vh;
  overflow: auto;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
}

.sql-statement__params table {
  width: 100%;
  font-size: 13px;
  border-collapse: collapse;
}

.sql-statement__params th,
.sql-statement__params td {
  padding: 6px 12px;
  text-align: left;
  vertical-align: top;
  border-bottom: 1px solid var(--el-border-color-lighter);
}

.sql-statement__params th {
  position: sticky;
  top: 0;
  font-weight: 500;
  white-space: nowrap;
  color: var(--el-text-color-secondary);
  background: var(--el-bg-color);
}

.sql-statement__params td:not(:last-child) {
  white-space: nowrap;
}

.sql-statement__params td:last-child {
  width: 100%;
}

.sql-statement__params code {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  background: var(--el-fill-color-light);
}

.sql-statement__empty {
  color: var(--el-text-color-secondary);
}
</style>
