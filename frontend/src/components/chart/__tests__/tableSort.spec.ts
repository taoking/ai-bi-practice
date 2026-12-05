import { describe, expect, it } from 'vitest'
import type { CellValue, ResultColumn } from '../../../api/types'
import { columnToSort, findSortColumn, sortRows } from '../tableSort'

const col = (rows: CellValue[][], i = 0) => rows.map((r) => r[i])

describe('sortRows', () => {
  it('sorts numbers numerically, empty cells last in both directions', () => {
    const rows: CellValue[][] = [[10], [null], [9.5], [100], [null], [-1]]
    expect(col(sortRows(rows, 0, 'ASC', 'DECIMAL'))).toEqual([-1, 9.5, 10, 100, null, null])
    expect(col(sortRows(rows, 0, 'DESC', 'DECIMAL'))).toEqual([100, 10, 9.5, -1, null, null])
  })

  it('sorts dates and date-times in time order', () => {
    const rows: CellValue[][] = [['2026-01-10'], ['2025-12-31'], ['2026-01-02']]
    expect(col(sortRows(rows, 0, 'ASC', 'DATE'))).toEqual(['2025-12-31', '2026-01-02', '2026-01-10'])
    const times: CellValue[][] = [['2026-01-01T10:00:00'], ['2026-01-01T09:59:59']]
    expect(col(sortRows(times, 0, 'ASC', 'DATETIME'))).toEqual(['2026-01-01T09:59:59', '2026-01-01T10:00:00'])
  })

  it('sorts strings with a Chinese collation and numbers inside strings naturally', () => {
    const rows: CellValue[][] = [['b10'], ['b9'], ['a']]
    expect(col(sortRows(rows, 0, 'ASC', 'STRING'))).toEqual(['a', 'b9', 'b10'])
  })

  it('sorts booleans false before true', () => {
    expect(col(sortRows([[true], [false], [null]], 0, 'ASC', 'BOOLEAN'))).toEqual([false, true, null])
  })

  it('is stable, sorts by the given column and leaves the input alone', () => {
    const rows: CellValue[][] = [
      ['x', 1],
      ['y', 0],
      ['z', 1],
    ]
    const before = structuredClone(rows)
    expect(col(sortRows(rows, 1, 'DESC', 'INTEGER'))).toEqual(['x', 'z', 'y'])
    expect(rows).toEqual(before)
  })
})

describe('columnToSort / findSortColumn (US-42 editor sort)', () => {
  const resultColumns: ResultColumn[] = [
    { key: 'd0', kind: 'DIMENSION', fieldId: 101, label: '区域', dataType: 'STRING' },
    { key: 'm0', kind: 'MEASURE', fieldId: 104, label: '金额', dataType: 'DECIMAL', aggregation: 'SUM' },
    { key: 'm1', kind: 'MEASURE', fieldId: 104, label: '金额', dataType: 'DECIMAL', aggregation: 'AVG' },
    { key: 'c0', kind: 'COLUMN', fieldId: 107, label: 'payload', dataType: 'UNKNOWN' },
    { key: 'c1', kind: 'COLUMN', fieldId: null, label: 'raw', dataType: 'STRING' },
  ]

  it('builds a Sort key for dimension, detail column and measure, ignoring UNKNOWN / null fieldId', () => {
    expect(columnToSort(resultColumns[0], 'ASC')).toEqual({ fieldId: 101, direction: 'ASC' })
    expect(columnToSort(resultColumns[1], 'DESC')).toEqual({ fieldId: 104, aggregation: 'SUM', direction: 'DESC' })
    expect(columnToSort(resultColumns[2], 'ASC')).toEqual({ fieldId: 104, aggregation: 'AVG', direction: 'ASC' })
    expect(columnToSort(resultColumns[3], 'ASC')).toBeNull()
    expect(columnToSort(resultColumns[4], 'ASC')).toBeNull()
  })

  it('finds the matching column by fieldId and aggregation (distinguishing two measures on one field)', () => {
    expect(findSortColumn(resultColumns, { fieldId: 101, direction: 'ASC' })?.key).toBe('d0')
    expect(findSortColumn(resultColumns, { fieldId: 104, aggregation: 'SUM', direction: 'DESC' })?.key).toBe('m0')
    expect(findSortColumn(resultColumns, { fieldId: 104, aggregation: 'AVG', direction: 'ASC' })?.key).toBe('m1')
    expect(findSortColumn(resultColumns, { fieldId: 107, direction: 'ASC' })).toBeNull()
    expect(findSortColumn(resultColumns, null)).toBeNull()
  })
})
