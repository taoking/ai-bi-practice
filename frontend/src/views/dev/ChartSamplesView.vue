<script setup lang="ts">
// G3 sample page (Sprint-2 §1, #101): the four Sprint 2 chart types drawn from fixed data, each in
// the real ChartContainer, so `data-render-state="ready"` can be checked in a browser. Routed only
// under `npm run dev:fixtures` (router/index.ts); never part of a build (`npm run check:dist`).
import { ref } from 'vue'
import type { SpecIssue } from '../../spec/validate'
import { chartTypes } from '../../charts/index'
import ChartContainer from '../../components/chart/ChartContainer.vue'
import { FieldZone, type FieldZoneValue } from '../../components/editor'
import { chartSamples } from '../../test/fixtures/chartSamples'
import { ordersDataset } from '../../test/fixtures/datasets'

/** Type-picker order of the registry (US-50), shown for checking it by eye. */
const types = chartTypes.list().map((m) => ({ type: m.type, label: m.label, icon: m.icon }))

// The field zone (US-48, #102) on the fixed orders dataset, to try native drag and drop in a real
// browser. It starts from the bar sample's fields and does not drive the charts above (no query
// in Sprint 2).
const fieldZone = ref<FieldZoneValue>({
  dimensions: [{ fieldId: 101 }],
  measures: [{ fieldId: 104, aggregation: 'SUM' }],
  filters: [],
})
const fieldIssues = ref<SpecIssue[]>([])
</script>

<template>
  <div class="chart-samples">
    <header class="chart-samples__header">
      <h1>图表样例</h1>
      <p class="chart-samples__note">
        固定数据（src/test/fixtures），只在 <code>npm run dev:fixtures</code> 下可见。
        没起后端时，路由守卫查登录态会提示一次"无法连接服务器"，不影响本页。
      </p>
      <ol
        class="chart-samples__types"
        data-testid="chart-type-order"
      >
        <li
          v-for="t in types"
          :key="t.type"
        >
          <component :is="t.icon" />
          <span>{{ t.label }}</span>
        </li>
      </ol>
    </header>
    <div class="chart-samples__grid">
      <section
        v-for="s in chartSamples"
        :key="s.sample"
        class="chart-samples__card"
        :data-sample="s.sample"
      >
        <h2>{{ s.title }}</h2>
        <div class="chart-samples__chart">
          <ChartContainer
            :spec="s.spec"
            :result="s.result"
          />
        </div>
      </section>
    </div>
    <section
      class="chart-samples__card chart-samples__fields"
      data-testid="field-zone-sample"
    >
      <h2>字段区（柱状图，数据集"{{ ordersDataset.name }}"）</h2>
      <p class="chart-samples__note">
        拖放或用字段右侧菜单添加；不连动上面的图表。新加的筛选会提示缺值，运算符和值的编辑在 Sprint 3（US-52）。
      </p>
      <FieldZone
        v-model="fieldZone"
        :fields="ordersDataset.fields"
        :dataset-id="ordersDataset.id"
        chart-type="BAR"
        @issues="fieldIssues = $event"
      />
      <p
        class="chart-samples__note"
        data-testid="field-zone-issues"
      >
        校验：{{ fieldIssues.length === 0 ? '通过' : `${fieldIssues.length} 个问题` }}
      </p>
    </section>
  </div>
</template>

<style scoped>
.chart-samples {
  padding: 24px;
}

.chart-samples__header h1 {
  margin: 0 0 4px;
  font-size: 20px;
}

.chart-samples__note {
  margin: 0 0 12px;
  color: var(--el-text-color-secondary);
}

.chart-samples__types {
  display: flex;
  gap: 16px;
  padding: 0;
  margin: 0 0 16px;
  list-style: none;
}

.chart-samples__types li {
  display: flex;
  align-items: center;
  gap: 4px;
}

.chart-samples__grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(420px, 1fr));
  gap: 16px;
}

.chart-samples__card {
  padding: 12px;
  border: 1px solid var(--el-border-color);
  border-radius: 4px;
}

.chart-samples__card h2 {
  margin: 0 0 8px;
  font-size: 14px;
  font-weight: 600;
}

.chart-samples__chart {
  height: 320px;
}

.chart-samples__fields {
  margin-top: 16px;
}
</style>
