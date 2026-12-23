// How the "查看 SQL" dialog names the statements of a pivot table (US-53, US-94), for the level
// combinations of `PivotOptions` in openapi.yaml.
import { describe, expect, it } from 'vitest'
import { generatedSql } from '../../../test/fixtures/generatedSql'
import { statementsOf } from '../sqlStatements'

/** Titles of the additional statements for levels written as [rowDimensionCount, bySeries]. */
function titles(levels: [number, boolean][]): (string | undefined)[] {
  const additionalStatements = levels.map(([rowDimensionCount, bySeries]) => ({
    rowDimensionCount, bySeries, sql: '', params: [], limit: 1, sqlSha256: '0'.repeat(16),
  }))
  return statementsOf({ ...generatedSql, additionalStatements }).slice(1).map((s) => s.title)
}

describe('statementsOf', () => {
  it('3 rows, columns, everything on: 8 statements, all named differently', () => {
    const all = titles([[0, true], [3, false], [2, true], [2, false], [1, true], [1, false], [0, false]])
    expect(all).toEqual([
      '列总计（也用来确定有哪些列）',
      '行总计',
      '小计（按前 2 个行维度，分列）',
      '小计的行总计（按前 2 个行维度）',
      '小计（按前 1 个行维度，分列）',
      '小计的行总计（按前 1 个行维度）',
      '右下角总计',
    ])
  })

  it('without row totals or subtotals', () => {
    expect(titles([[0, true], [1, true]])).toEqual(['列总计（也用来确定有哪些列）', '小计（按前 1 个行维度，分列）'])
    expect(titles([[0, true], [1, false], [0, false]])).toEqual(['列总计（也用来确定有哪些列）', '行总计', '右下角总计'])
  })

  it('without column dimensions there are no row totals: every level with rows is a subtotal', () => {
    expect(titles([[2, false], [1, false], [0, false]])).toEqual(['小计（按前 2 个行维度）', '小计（按前 1 个行维度）', '总计'])
    expect(titles([[0, false]])).toEqual(['总计'])
  })
})
