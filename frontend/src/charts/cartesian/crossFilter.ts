// Clicks on bar and line charts (US-64): a bar or point stands for its X value, plus its series
// value when a dimension splits the series. Measures as series add nothing.
import type { QueryResult } from '../../api/types'
import { toSelections, type ChartPicker } from '../crossFilter'
import { pivot } from './pivot'

/** `timeOrder` must be the one the chart was rendered with: it decides what a data index means. */
export function cartesianPicker(result: QueryResult, { timeOrder }: { timeOrder: boolean }): ChartPicker {
  const { keys, dimColumn, series, seriesColumn } = pivot(result, { timeOrder })
  return {
    pick(point) {
      if (point.kind !== 'mark') return null
      const s = series[point.seriesIndex]
      // No value: nothing is drawn there.
      if (!s || (s.data[point.dataIndex] ?? null) === null) return null
      const cells = [{ column: dimColumn, value: keys[point.dataIndex] }]
      if (seriesColumn) cells.push({ column: seriesColumn, value: s.key ?? null })
      return toSelections(cells)
    },
    *points() {
      for (let seriesIndex = 0; seriesIndex < series.length; seriesIndex++) {
        for (let dataIndex = 0; dataIndex < keys.length; dataIndex++) yield { kind: 'mark', seriesIndex, dataIndex }
      }
    },
  }
}
