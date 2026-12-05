// The chart editor's spec draft helpers (#146), on the app's registry.
import { describe, expect, it } from 'vitest'
import type { BarChartSpec, ChartSpec, LineChartSpec, TableChartSpec } from '../../../api/types'
import { chartTypes } from '../../../charts/index'
import { ordersDataset } from '../../../test/fixtures/datasets'
import {
  describeDropped,
  isOptionShown,
  missingChannels,
  newSpec,
  optionValue,
  pruneSorts,
  visibleChannels,
  withOption,
  withZoneValue,
  zonesOf,
  zoneValueOf,
} from '../specDraft'

const fields = ordersDataset.fields

const bar: BarChartSpec = {
  specVersion: 1,
  datasetId: 1,
  chartType: 'BAR',
  dimensions: [{ fieldId: 101 }],
  measures: [{ fieldId: 104, aggregation: 'SUM' }],
  sorts: [{ fieldId: 104, aggregation: 'SUM', direction: 'DESC' }],
  options: { showLegend: false },
}

const detail: TableChartSpec = {
  specVersion: 1,
  datasetId: 1,
  chartType: 'TABLE',
  mode: 'DETAIL',
  columns: [{ fieldId: 101 }],
}

describe('newSpec', () => {
  it('starts with the first registered type, empty channels and its default options', () => {
    expect(newSpec(5)).toEqual({
      specVersion: 1,
      datasetId: 5,
      chartType: 'BAR',
      dimensions: [],
      measures: [],
      series: [],
      filters: [],
      options: { orientation: 'VERTICAL', stacking: 'GROUPED', showLegend: true, showLabels: false },
    })
  })
})

describe('zones', () => {
  it('shows the type channels with their names, then the filters', () => {
    expect(zonesOf(bar)).toEqual([
      { key: 'dimensions', label: 'X 轴' },
      { key: 'measures', label: '度量' },
      { key: 'series', label: '系列' },
      { key: 'filters', label: '筛选' },
    ])
  })

  it('shows only the channels of the table mode', () => {
    expect(visibleChannels(detail).map((c) => c.key)).toEqual(['columns'])
    expect(visibleChannels({ ...detail, mode: 'AGGREGATE' }).map((c) => c.key)).toEqual(['dimensions', 'measures'])
  })

  it('reads the lists, with series and columns only when the spec has them', () => {
    expect(zoneValueOf(bar)).toEqual({ dimensions: [{ fieldId: 101 }], measures: bar.measures, filters: [] })
    expect(zoneValueOf(detail)).toMatchObject({ columns: [{ fieldId: 101 }], dimensions: [], measures: [] })
  })

  it('writes back only the zones shown, and drops sorts left without their item', () => {
    const zones = zonesOf(bar)
    const next = withZoneValue(bar, { dimensions: [{ fieldId: 102 }], measures: [], filters: [], columns: [] }, zones)
    expect(next).toEqual({ ...bar, dimensions: [{ fieldId: 102 }], measures: [], series: [], filters: [], sorts: [] })
    expect(next).not.toHaveProperty('columns')
  })
})

describe('pruneSorts', () => {
  it('keeps the spec itself when every sort matches', () => {
    expect(pruneSorts(bar)).toBe(bar)
  })

  it('matches measures by field and aggregation, dimensions and series by field', () => {
    const line: LineChartSpec = {
      ...bar,
      chartType: 'LINE',
      series: [{ fieldId: 102 }],
      measures: [{ fieldId: 104, aggregation: 'AVG' }],
      sorts: [
        { fieldId: 104, aggregation: 'SUM', direction: 'DESC' },
        { fieldId: 102, direction: 'ASC' },
      ],
      options: {},
    }
    expect(pruneSorts(line)).toMatchObject({ sorts: [{ fieldId: 102, direction: 'ASC' }] })
  })

  it('in detail mode, matches columns only', () => {
    const spec: ChartSpec = { ...detail, sorts: [{ fieldId: 101, direction: 'ASC' }, { fieldId: 104, direction: 'ASC' }] }
    expect(pruneSorts(spec)).toMatchObject({ sorts: [{ fieldId: 101, direction: 'ASC' }] })
  })
})

describe('missingChannels', () => {
  it('lists channels short of their minimum, by the type channel names', () => {
    expect(missingChannels({ ...bar, dimensions: [], measures: [] })).toEqual([
      '「X 轴」还需要 1 个字段',
      '「度量」还需要 1 个字段',
    ])
    expect(missingChannels(bar)).toEqual([])
    expect(missingChannels({ ...detail, columns: [] })).toEqual(['「列」还需要 1 个字段'])
  })
})

describe('describeDropped', () => {
  const line: LineChartSpec = {
    specVersion: 1,
    datasetId: 1,
    chartType: 'LINE',
    dimensions: [{ fieldId: 102, timeGrain: 'MONTH' }],
    series: [{ fieldId: 101 }],
    measures: [{ fieldId: 104, aggregation: 'SUM' }],
    sorts: [{ fieldId: 104, aggregation: 'SUM', direction: 'DESC' }],
  }

  it('names the channel of the previous type, the field and its aggregation or time grain', () => {
    expect(describeDropped(line, 'dimensions[0]', fields)).toBe('X 轴「下单日期（按月）」')
    expect(describeDropped(line, 'series[0]', fields)).toBe('系列「区域」')
    expect(describeDropped(line, 'measures[0]', fields)).toBe('度量「金额（求和）」')
    expect(describeDropped(line, 'sorts[0]', fields)).toBe('排序「金额（求和）」')
    expect(describeDropped(detail, 'columns[0]', fields)).toBe('列「区域」')
  })

  it('falls back to the field id, or the path itself', () => {
    expect(describeDropped({ ...line, series: [{ fieldId: 999 }] }, 'series[0]', fields)).toBe('系列「字段 999」')
    expect(describeDropped(line, 'series[5]', fields)).toBe('series[5]')
    expect(describeDropped(line, 'options.area', fields)).toBe('options.area')
  })
})

describe('style options', () => {
  const line: LineChartSpec = { ...bar, chartType: 'LINE', options: { area: true } }

  it('reads a set value, or else the type default', () => {
    expect(optionValue(bar, 'showLegend')).toBe(false)
    expect(optionValue(bar, 'orientation')).toBe('VERTICAL')
    expect(optionValue({ ...bar, chartType: 'KPI', options: {} } as ChartSpec, 'target')).toBeNull()
  })

  it('shows "堆叠" of a line chart only for areas', () => {
    const stacked = chartTypes.get('LINE').styleOptions.find((o) => o.key === 'stacked')!
    expect(isOptionShown(line, stacked)).toBe(true)
    expect(isOptionShown({ ...line, options: { area: false } }, stacked)).toBe(false)
    expect(isOptionShown({ ...line, options: {} }, stacked)).toBe(false)
  })

  it('sets one option, keeping the others', () => {
    expect(withOption(bar, 'showLabels', true).options).toEqual({ showLegend: false, showLabels: true })
    expect(withOption({ ...bar, options: undefined }, 'showLabels', true).options).toEqual({ showLabels: true })
  })
})
