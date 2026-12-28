// Unit tests for pure dashboard global filter helpers and validation (PRD US-63).
import { describe, expect, it } from 'vitest'
import { ApiError } from '../../../api/errors'
import type { DashboardChartSummary, DashboardFilter } from '../../../api/types'
import { filtersInUse } from '../access'
import {
  activeFilterValues,
  affectedChartIds,
  areFiltersEqual,
  canFilterBeMultiple,
  chartFilterValuesForChart,
  cloneFilters,
  defaultFilterTypeForDataType,
  FILTER_ID_PATTERN,
  filterAppliesToChart,
  generateFilterId,
  initialFilterValueMap,
  isFieldCompatibleWithFilterType,
  isStaleFilterIdError,
  normalizeFilterValues,
  parseSelectValueForType,
  pruneExcludedChartIds,
  reconcileFilterValueMap,
  validateDashboardFilter,
} from '../filters'

const charts: DashboardChartSummary[] = [
  { id: 7, name: '各区域销售额', chartType: 'BAR', datasetId: 1, accessible: true, ownerId: 2, ownerName: '编辑者' },
  { id: 8, name: '订单明细表', chartType: 'TABLE', datasetId: 1, accessible: true, ownerId: 1, ownerName: '管理员' },
  { id: 9, name: '客户总数', chartType: 'KPI', datasetId: 2, accessible: true, ownerId: 1, ownerName: '管理员' },
]

const regionFilter: DashboardFilter = {
  id: 'f_region',
  name: '区域',
  type: 'SELECT',
  multiple: true,
  datasetId: 1,
  fieldId: 101,
  excludedChartIds: [8],
  defaultValues: ['华东'],
}

const dateFilter: DashboardFilter = {
  id: 'f_date',
  name: '下单日期',
  type: 'DATE_RANGE',
  multiple: false,
  datasetId: 1,
  fieldId: 102,
  excludedChartIds: [],
  defaultValues: ['2026-01-01', '2026-06-30'],
}

describe('dashboard/filters', () => {
  it('generateFilterId matches contract pattern and avoids collisions', () => {
    const existing = new Set(['f_1', 'f_2'])
    const id = generateFilterId(existing)
    expect(id).toMatch(FILTER_ID_PATTERN)
    expect(existing.has(id)).toBe(false)
  })

  it('enforces field dataType compatibility and forbids multi-select on BOOLEAN', () => {
    expect(isFieldCompatibleWithFilterType('STRING', 'SELECT')).toBe(true)
    expect(isFieldCompatibleWithFilterType('INTEGER', 'SELECT')).toBe(true)
    expect(isFieldCompatibleWithFilterType('DECIMAL', 'SELECT')).toBe(true)
    expect(isFieldCompatibleWithFilterType('BOOLEAN', 'SELECT')).toBe(true)
    expect(isFieldCompatibleWithFilterType('DATE', 'SELECT')).toBe(false)
    expect(isFieldCompatibleWithFilterType('DATETIME', 'DATE_RANGE')).toBe(true)
    expect(isFieldCompatibleWithFilterType('DATE', 'DATE_RANGE')).toBe(true)
    expect(isFieldCompatibleWithFilterType('UNKNOWN', 'SELECT')).toBe(false)
    expect(isFieldCompatibleWithFilterType('UNKNOWN', 'DATE_RANGE')).toBe(false)

    expect(defaultFilterTypeForDataType('STRING')).toBe('SELECT')
    expect(defaultFilterTypeForDataType('DATETIME')).toBe('DATE_RANGE')
    expect(defaultFilterTypeForDataType('UNKNOWN')).toBeNull()

    expect(canFilterBeMultiple('STRING', 'SELECT')).toBe(true)
    expect(canFilterBeMultiple('INTEGER', 'SELECT')).toBe(true)
    expect(canFilterBeMultiple('BOOLEAN', 'SELECT')).toBe(false)
    expect(canFilterBeMultiple('DATE', 'DATE_RANGE')).toBe(false)
  })

  it('computes chart scope respecting datasetId and excludedChartIds', () => {
    expect(filterAppliesToChart(regionFilter, charts[0])).toBe(true)
    expect(filterAppliesToChart(regionFilter, charts[1])).toBe(false) // excluded
    expect(filterAppliesToChart(regionFilter, charts[2])).toBe(false) // different dataset
    expect(affectedChartIds(regionFilter, charts)).toEqual([7])
    expect(affectedChartIds(dateFilter, charts)).toEqual([7, 8])
  })

  it('normalizes SELECT and DATE_RANGE filter values cleanly', () => {
    expect(normalizeFilterValues({ type: 'SELECT', multiple: false }, ['华东', '华北'])).toEqual(['华东'])
    expect(normalizeFilterValues({ type: 'SELECT', multiple: true }, ['华东', '', null, '华东', '华北'])).toEqual([
      '华东',
      '',
      '华北',
    ])
    expect(normalizeFilterValues({ type: 'DATE_RANGE', multiple: false }, [null, null])).toEqual([])
    expect(normalizeFilterValues({ type: 'DATE_RANGE', multiple: false }, ['2026-01-01', null])).toEqual([
      '2026-01-01',
      null,
    ])
    expect(normalizeFilterValues({ type: 'DATE_RANGE', multiple: false }, ['bad-date', '2026-02-01'])).toEqual([
      null,
      '2026-02-01',
    ])
  })

  it('builds per-chart FilterValueInput skipping excluded charts, other datasets and empty filters', () => {
    const map = initialFilterValueMap([regionFilter, dateFilter])
    expect(chartFilterValuesForChart([regionFilter, dateFilter], map, charts[0])).toEqual([
      { filterId: 'f_region', values: ['华东'] },
      { filterId: 'f_date', values: ['2026-01-01', '2026-06-30'] },
    ])
    expect(chartFilterValuesForChart([regionFilter, dateFilter], map, charts[1])).toEqual([
      { filterId: 'f_date', values: ['2026-01-01', '2026-06-30'] },
    ])
    expect(chartFilterValuesForChart([regionFilter, dateFilter], map, charts[2])).toEqual([])
  })

  it('activeFilterValues keeps every filter with a value, normalized like the data request (#374)', () => {
    const otherDataset: DashboardFilter = { ...regionFilter, id: 'f_customer', datasetId: 2 }
    const empty: DashboardFilter = { ...regionFilter, id: 'f_empty' }
    const reversed: DashboardFilter = { ...dateFilter, id: 'f_reversed' }
    const filters = [regionFilter, dateFilter, otherDataset, empty, reversed]
    const values = new Map([
      ['f_region', ['华东', null, '华东', '华北']],
      ['f_date', ['2026-01-01', null]],
      ['f_customer', ['华南']],
      ['f_empty', []],
      ['f_reversed', ['2026-06-30', '2026-01-01']],
    ])
    const all = activeFilterValues(filters, values)
    expect(all).toEqual([
      { filterId: 'f_region', values: ['华东', '华北'] },
      { filterId: 'f_date', values: ['2026-01-01', null] },
      { filterId: 'f_customer', values: ['华南'] },
    ])
    // The data request sends exactly the applicable part of it.
    expect(chartFilterValuesForChart(filters, values, charts[0])).toEqual(all.slice(0, 2))
    expect(chartFilterValuesForChart(filters, values, charts[2])).toEqual(all.slice(2))
  })

  it('keeps a saved filter ID as a data key through initialization, reconciliation and querying', () => {
    const saved = { ...regionFilter, id: 'constructor' }
    const filters = [saved]
    const defaults = initialFilterValueMap(filters)
    expect(defaults.get(saved.id)).toEqual(['华东'])

    const selected = new Map(defaults).set(saved.id, ['华北'])
    const reloaded = reconcileFilterValueMap(filters, filters, selected)
    expect(chartFilterValuesForChart(filters, reloaded, charts[0])).toEqual([
      { filterId: saved.id, values: ['华北'] },
    ])
  })

  it('prunes excludedChartIds not in layout', () => {
    const pruned = pruneExcludedChartIds([regionFilter], new Set([7]))
    expect(pruned[0].excludedChartIds).toEqual([])
  })

  it('reconciles runtime values when filters change on reload', () => {
    const nextFilters: DashboardFilter[] = [
      { ...regionFilter, multiple: false },
      {
        id: 'f_new',
        name: '状态',
        type: 'SELECT',
        multiple: false,
        datasetId: 1,
        fieldId: 106,
        excludedChartIds: [],
        defaultValues: [true],
      },
    ]
    const next = reconcileFilterValueMap([regionFilter, dateFilter], nextFilters, new Map([
      ['f_region', ['华北', '华南']],
      ['f_date', ['2026-03-01', null]],
    ]))
    expect(next).toEqual(new Map<string, (string | boolean)[]>([
      ['f_region', ['华北']], // narrowed to single-select
      ['f_new', [true]], // new filter initialized to defaultValues
    ]))
  })

  it('validates filter rules including BOOLEAN multi-select rejection and date ordering', () => {
    const badBool: DashboardFilter = {
      id: 'f_bool',
      name: '是否VIP',
      type: 'SELECT',
      multiple: true,
      datasetId: 1,
      fieldId: 106,
      excludedChartIds: [],
      defaultValues: [],
    }
    expect(validateDashboardFilter(badBool, { fieldDataType: 'BOOLEAN' })).toContain('布尔字段不支持多选')

    const badDateOrder: DashboardFilter = {
      ...dateFilter,
      defaultValues: ['2026-12-31', '2026-01-01'],
    }
    expect(validateDashboardFilter(badDateOrder, { fieldDataType: 'DATE' })).toContain('开始日期不能晚于结束日期')

    const badId: DashboardFilter = { ...regionFilter, id: 'bad id!' }
    expect(validateDashboardFilter(badId).length).toBeGreaterThan(0)
    expect(validateDashboardFilter(regionFilter, { existingIds: new Set(['f_region']) })).toContain(
      '筛选器 ID 在仪表盘内重复',
    )
    expect(validateDashboardFilter(regionFilter, { layoutChartIds: new Set([7]) })).toContain(
      '排除的图表不在当前仪表盘布局中',
    )
  })

  it('detects 400 VALIDATION_FAILED on stale filterValues[i].filterId', () => {
    const staleErr = new ApiError(400, {
      code: 'VALIDATION_FAILED',
      message: '参数错误',
      fieldErrors: [{ field: 'filterValues[0].filterId', code: 'NOT_FOUND', message: '筛选器不存在' }],
    })
    const otherErr = new ApiError(400, {
      code: 'VALIDATION_FAILED',
      message: '参数错误',
      fieldErrors: [{ field: 'filterValues[0].values[0]', code: 'TYPE_MISMATCH', message: '类型错误' }],
    })
    expect(isStaleFilterIdError(staleErr)).toBe(true)
    expect(isStaleFilterIdError(otherErr)).toBe(false)
    expect(isStaleFilterIdError(new Error('network'))).toBe(false)
  })

  it('clones and compares filters accurately', () => {
    const cloned = cloneFilters([regionFilter, dateFilter])
    expect(areFiltersEqual([regionFilter, dateFilter], cloned)).toBe(true)
    cloned[0].excludedChartIds = []
    expect(areFiltersEqual([regionFilter, dateFilter], cloned)).toBe(false)
  })

  it('parses manual values according to field dataType', () => {
    expect(parseSelectValueForType(' 华东 ', 'STRING')).toBe(' 华东 ')
    expect(parseSelectValueForType('', 'STRING')).toBe('')
    expect(parseSelectValueForType('42', 'INTEGER')).toBe(42)
    expect(parseSelectValueForType('3.14', 'INTEGER')).toBeNull()
    expect(parseSelectValueForType('3.14', 'DECIMAL')).toBe(3.14)
    expect(parseSelectValueForType('是', 'BOOLEAN')).toBe(true)
    expect(parseSelectValueForType('false', 'BOOLEAN')).toBe(false)
    expect(parseSelectValueForType('abc', 'DECIMAL')).toBeNull()
  })
})

describe('filtersInUse (#644, US-98)', () => {
  it('goes by whether the user may see the chart, not by what is known about it', () => {
    const [bar, , kpi] = charts
    expect(filtersInUse([regionFilter], [bar, kpi])).toEqual([regionFilter])
    expect(filtersInUse([regionFilter], [{ ...bar, accessible: false }, kpi])).toEqual([])
    expect(filtersInUse([{ ...regionFilter, excludedChartIds: [bar.id] }], [bar])).toEqual([])
  })
})
