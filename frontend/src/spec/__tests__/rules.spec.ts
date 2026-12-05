import { describe, expect, it } from 'vitest'
import { sortMatchesSelection, type SortSelection } from '../rules'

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
