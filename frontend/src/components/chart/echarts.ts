// The ECharts parts the chart types use, registered once (tree-shaken `echarts/core` build, not
// the full bundle). A chart type whose option needs another series type or component adds it here
// (#101: bar, line; Sprint 4: pie). EChart.vue gets `init` from here, so tests can mock this file.
import { init, use, type EChartsType } from 'echarts/core'
import { BarChart, LineChart, PieChart } from 'echarts/charts'
import { DatasetComponent, GridComponent, LegendComponent, TooltipComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'

use([BarChart, LineChart, PieChart, DatasetComponent, GridComponent, LegendComponent, TooltipComponent, CanvasRenderer])

export { init, type EChartsType }
