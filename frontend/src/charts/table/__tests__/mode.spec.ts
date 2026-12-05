// Switching a table between detail and summary mode in the editor (#146, US-42), through the
// registry as the editor does.
import { describe, expect, it } from 'vitest'
import type { ChartSpec, TableChartSpec } from '../../../api/types'
import { chartTypes } from '../../index'
import { ordersDataset } from '../../../test/fixtures/datasets'

const fields = ordersDataset.fields

function table(rest: Partial<TableChartSpec>): TableChartSpec {
  return {
    specVersion: 1,
    datasetId: 1,
    chartType: 'TABLE',
    mode: 'DETAIL',
    columns: [],
    dimensions: [],
    measures: [],
    filters: [],
    sorts: [],
    options: { pageSize: 50 },
    ...rest,
  }
}

const valid = (spec: ChartSpec) =>
  chartTypes.validate(spec, { fieldsOf: (id) => (id === 1 ? fields : undefined) }).map((i) => i.message)

describe('table modes', () => {
  it('lists the modes of types that have them only', () => {
    expect(chartTypes.modes('TABLE')).toEqual(['DETAIL', 'AGGREGATE'])
    expect(chartTypes.modes('BAR')).toEqual([])
  })

  it('has no mode switch for other types', () => {
    const bar: ChartSpec = { specVersion: 1, datasetId: 1, chartType: 'BAR', dimensions: [], measures: [] }
    expect(chartTypes.switchMode(bar, 'DETAIL', fields)).toBeNull()
  })

  it('detail → summary: columns become dimensions, UNKNOWN ones and their sorts are dropped', () => {
    const prev = table({
      columns: [{ fieldId: 101 }, { fieldId: 107 }, { fieldId: 104 }],
      sorts: [
        { fieldId: 107, direction: 'ASC' },
        { fieldId: 104, direction: 'DESC' },
      ],
      filters: [{ fieldId: 101, operator: 'EQ', values: ['华东'] }],
      limit: 30,
    })
    const result = chartTypes.switchMode(prev, 'AGGREGATE', fields)
    expect(result?.dropped).toEqual(['columns[1]', 'sorts[0]'])
    expect(result?.spec).toEqual(
      table({
        mode: 'AGGREGATE',
        dimensions: [{ fieldId: 101 }, { fieldId: 104 }],
        sorts: [{ fieldId: 104, direction: 'DESC' }],
        filters: [{ fieldId: 101, operator: 'EQ', values: ['华东'] }],
        limit: 30,
      }),
    )
    expect(valid(result!.spec)).toEqual([])
  })

  it('summary → detail: each field once as a column; measure sorts are dropped', () => {
    const prev = table({
      mode: 'AGGREGATE',
      dimensions: [{ fieldId: 101 }, { fieldId: 102, timeGrain: 'MONTH' }],
      measures: [
        { fieldId: 104, aggregation: 'SUM' },
        { fieldId: 104, aggregation: 'AVG' },
        { fieldId: 101, aggregation: 'COUNT_DISTINCT' },
      ],
      sorts: [
        { fieldId: 102, direction: 'ASC' },
        { fieldId: 104, aggregation: 'SUM', direction: 'DESC' },
      ],
    })
    const result = chartTypes.switchMode(prev, 'DETAIL', fields)
    expect(result?.dropped).toEqual(['measures[1]', 'measures[2]', 'sorts[1]'])
    expect(result?.spec).toEqual(
      table({
        columns: [{ fieldId: 101 }, { fieldId: 102 }, { fieldId: 104 }],
        sorts: [{ fieldId: 102, direction: 'ASC' }],
      }),
    )
    expect(valid(result!.spec)).toEqual([])
  })

  it('same mode: kept as it is', () => {
    const prev = table({ columns: [{ fieldId: 101 }] })
    const result = chartTypes.switchMode(prev, 'DETAIL', fields)
    expect(result).toEqual({ spec: prev, dropped: [] })
    expect(result?.spec).not.toBe(prev)
  })
})
