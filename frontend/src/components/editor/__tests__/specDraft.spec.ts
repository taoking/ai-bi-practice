// The chart editor's spec draft helpers (#146), on the app's registry.
import { describe, expect, it } from 'vitest'
import type { BarChartSpec, ChartSpec, LineChartSpec, TableChartSpec } from '../../../api/types'
import { chartTypes } from '../../../charts/index'
import { ordersDataset } from '../../../test/fixtures/datasets'
import {
  applyZoneValue,
  describeDropped,
  isOptionShown,
  missingChannels,
  newSpec,
  optionValue,
  pruneSorts,
  pruneSortsWithDropped,
  sortCandidates,
  specReasonMessages,
  visibleChannels,
  withLimit,
  withOption,
  withSort,
  withSorts,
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
    expect(pruneSortsWithDropped(spec)).toEqual({
      spec: { ...detail, sorts: [{ fieldId: 101, direction: 'ASC' }] },
      dropped: ['sorts[1]'],
    })
  })

  it('applyZoneValue reports dropped sort paths so the editor does not discard them silently (#146 review)', () => {
    const zones = zonesOf(bar)
    const { spec, dropped } = applyZoneValue(
      bar,
      { dimensions: [{ fieldId: 101 }], measures: [{ fieldId: 105, aggregation: 'SUM' }], filters: [] },
      zones,
    )
    expect(dropped).toEqual(['sorts[0]'])
    expect(describeDropped(bar, dropped[0], fields)).toBe('排序「金额（求和）」')
    expect(spec).toMatchObject({ sorts: [] })
  })
})

describe('sortCandidates, withSorts and withLimit (US-52)', () => {
  it('lists dimensions, series and measures; skips UNKNOWN columns in DETAIL mode; empty for KPI', () => {
    expect(sortCandidates(bar, fields)).toEqual([
      { key: '101', fieldId: 101, label: '区域', defaultDirection: 'ASC' },
      { key: '104:SUM', fieldId: 104, aggregation: 'SUM', label: '金额（求和）', defaultDirection: 'DESC' },
    ])
    const detailWithUnknown: TableChartSpec = { ...detail, columns: [{ fieldId: 101 }, { fieldId: 107 }] }
    expect(sortCandidates(detailWithUnknown, fields)).toEqual([
      { key: '101', fieldId: 101, label: '区域', defaultDirection: 'ASC' },
    ])
    const kpi: ChartSpec = { specVersion: 1, datasetId: 1, chartType: 'KPI', measures: [{ fieldId: 104, aggregation: 'SUM' }] }
    expect(sortCandidates(kpi, fields)).toEqual([])
  })

  it('updates sorts and limit cleanly', () => {
    const updated = withSorts(bar, [{ fieldId: 101, direction: 'ASC' }])
    expect(updated).toMatchObject({ sorts: [{ fieldId: 101, direction: 'ASC' }] })
    const limited = withLimit(bar, 50)
    expect(limited.limit).toBe(50)
    expect(withLimit(limited, 50)).toBe(limited)
    expect(withLimit(limited, null)).not.toHaveProperty('limit')
    expect(withLimit(bar, null)).toBe(bar)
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
    expect(missingChannels({ ...detail, mode: 'AGGREGATE', columns: [], dimensions: [], measures: [] })).toEqual([
      '至少需要 1 个「维度」或「度量」',
    ])
  })
})

describe('specReasonMessages', () => {
  it('states each missing channel once using the type channel label, replacing generic CHANNEL_COUNT text', () => {
    const emptyBar: BarChartSpec = { ...bar, dimensions: [], measures: [] }
    expect(
      specReasonMessages(emptyBar, [
        { path: 'dimensions', reason: 'CHANNEL_COUNT', message: '维度必须恰好 1 个' },
        { path: 'measures', reason: 'CHANNEL_COUNT', message: '度量应为 1～5 个' },
        { path: 'filters[0].values', reason: 'VALUE_COUNT', message: 'EQ 需要 1 个值' },
        { path: 'filters[1].values', reason: 'VALUE_COUNT', message: 'EQ 需要 1 个值' },
      ]),
    ).toEqual(['「X 轴」还需要 1 个字段', '「度量」还需要 1 个字段', 'EQ 需要 1 个值'])
  })

  it('uses the channel label when a channel exceeds its maximum, and keeps R16 as is', () => {
    const twoDims: BarChartSpec = { ...bar, dimensions: [{ fieldId: 101 }, { fieldId: 102 }] }
    expect(
      specReasonMessages(twoDims, [
        { path: 'dimensions', reason: 'CHANNEL_COUNT', message: '维度必须恰好 1 个' },
      ]),
    ).toEqual(['「X 轴」最多 1 个字段'])

    expect(
      specReasonMessages(bar, [
        { path: 'measures', reason: 'CHANNEL_COUNT', message: '有系列维度时只能有一个度量' },
      ]),
    ).toEqual(['有系列维度时只能有一个度量'])
  })

  it('replaces the aggregate-table empty-channels issue without repeating it', () => {
    const emptyAgg: TableChartSpec = { ...detail, mode: 'AGGREGATE', columns: [], dimensions: [], measures: [] }
    expect(
      specReasonMessages(emptyAgg, [
        { path: 'dimensions', reason: 'CHANNEL_COUNT', message: '汇总模式至少要有一个维度或度量' },
      ]),
    ).toEqual(['至少需要 1 个「维度」或「度量」'])
  })
})

describe('withSort', () => {
  it('sets or clears the header sort, returning the same spec when unchanged', () => {
    const sort = { fieldId: 101, direction: 'ASC' as const }
    const sorted = withSort(detail, sort)
    expect(sorted).toMatchObject({ sorts: [sort] })
    expect(withSort(sorted, sort)).toBe(sorted)

    const cleared = withSort(sorted, null)
    expect(cleared).toMatchObject({ sorts: [] })
    expect(withSort(cleared, null)).toBe(cleared)
    expect(withSort(detail, null)).toBe(detail)
  })

  it('ignores types that have no sorts', () => {
    const kpi: ChartSpec = { specVersion: 1, datasetId: 1, chartType: 'KPI', measures: [{ fieldId: 104, aggregation: 'SUM' }] }
    expect(withSort(kpi, { fieldId: 104, aggregation: 'SUM', direction: 'DESC' })).toBe(kpi)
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
