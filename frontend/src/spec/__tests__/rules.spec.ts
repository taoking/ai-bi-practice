import { describe, expect, it } from 'vitest'
import { DEFAULT_LIMIT } from '../defaults'
import { CHANNEL_LIMITS, queryOptionsOf, sortMatchesSelection, sortRuleOf, SPEC_SHAPES, type SortSelection } from '../rules'

describe('sortMatchesSelection (R12)', () => {
  const aggregated: SortSelection = {
    dimensions: [{ fieldId: 101 }],
    series: [{ fieldId: 102 }],
    measures: [{ fieldId: 104, aggregation: 'SUM' }],
  }

  const detail: SortSelection = {
    mode: 'DETAIL',
    columns: [{ fieldId: 101 }, { fieldId: 104 }],
    dimensions: [{ fieldId: 102 }],
    measures: [{ fieldId: 104, aggregation: 'SUM' }],
  }

  it('matches dimensions and series by fieldId when not aggregated', () => {
    expect(sortMatchesSelection(aggregated, { fieldId: 101 })).toBe(true)
    expect(sortMatchesSelection(aggregated, { fieldId: 102 })).toBe(true)
    expect(sortMatchesSelection(aggregated, { fieldId: 104 })).toBe(false)
  })

  it('matches measures by both fieldId and aggregation', () => {
    expect(sortMatchesSelection(aggregated, { fieldId: 104, aggregation: 'SUM' })).toBe(true)
    expect(sortMatchesSelection(aggregated, { fieldId: 104, aggregation: 'AVG' })).toBe(false)
    expect(sortMatchesSelection(aggregated, { fieldId: 101, aggregation: 'COUNT' })).toBe(false)
  })

  it('in DETAIL mode, matches unaggregated columns only', () => {
    expect(sortMatchesSelection(detail, { fieldId: 101 })).toBe(true)
    expect(sortMatchesSelection(detail, { fieldId: 104 })).toBe(true)
    expect(sortMatchesSelection(detail, { fieldId: 104, aggregation: 'SUM' })).toBe(false)
    expect(sortMatchesSelection(detail, { fieldId: 102 })).toBe(false)
  })
})

describe('PIVOT tables (US-53)', () => {
  it('has 1-3 rows, 0-2 columns, 1-5 measures and the system row limit', () => {
    expect(CHANNEL_LIMITS.PIVOT).toEqual({
      dimensions: { min: 1, max: 3 },
      measures: { min: 1, max: 5 },
      series: { min: 0, max: 2 },
    })
    expect(DEFAULT_LIMIT.PIVOT).toBe(10000)
  })

  it('has the contract options', () => {
    expect(Object.keys(SPEC_SHAPES.PIVOT.options)).toEqual([
      'showRowTotals', 'showColumnTotals', 'showGrandTotal', 'showSubtotals', 'pageSize',
    ])
  })

  it('takes 5 sort keys that only set directions; the other types still take 3 (R12)', () => {
    expect(sortRuleOf('PIVOT')).toEqual({ max: 5, directionOnly: true })
    for (const type of ['TABLE', 'BAR', 'LINE'] as const) {
      expect(sortRuleOf(type), type).toEqual({ max: 3, directionOnly: false })
    }
    expect([sortRuleOf('KPI'), sortRuleOf('PIE')]).toEqual([null, null])
  })

  it('cannot be sorted by a selected measure', () => {
    const pivot: SortSelection = {
      chartType: 'PIVOT',
      dimensions: [{ fieldId: 101 }],
      series: [{ fieldId: 102 }],
      measures: [{ fieldId: 104, aggregation: 'SUM' }],
    }
    expect(sortMatchesSelection(pivot, { fieldId: 101 })).toBe(true)
    expect(sortMatchesSelection(pivot, { fieldId: 102 })).toBe(true)
    expect(sortMatchesSelection(pivot, { fieldId: 104, aggregation: 'SUM' })).toBe(false)
    expect(sortMatchesSelection({ ...pivot, chartType: 'BAR' }, { fieldId: 104, aggregation: 'SUM' })).toBe(true)
  })

  it('is the only type with options that change the query: all but the page size', () => {
    const { pageSize: _pageSize, ...others } = SPEC_SHAPES.PIVOT.options
    void _pageSize
    expect(queryOptionsOf('PIVOT')).toEqual(Object.keys(others))
    for (const type of ['TABLE', 'BAR', 'LINE', 'KPI', 'PIE'] as const) expect(queryOptionsOf(type), type).toEqual([])
  })
})
