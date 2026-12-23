// The statements of a `GeneratedSql` as the "查看 SQL" dialog lists them (PRD US-94). A pivot table
// (US-53) has one per level; the response says which by row dimension count and `bySeries` only.
import type { GeneratedSql, GeneratedSqlParam, GeneratedSqlStatement } from '../../api/types'

export interface SqlStatementView {
  /** Which level it computes; absent when it is the only statement. */
  title?: string
  sql: string
  params: readonly GeneratedSqlParam[]
  limit: number
  /** What the extra row in `LIMIT` is for. */
  limitPurpose: string
  sqlSha256: string
}

const TRUNCATION_CHECK = '用来判断结果是否截断'
const COLUMN_CHECK = '用来判断列数是否超过上限'

/** The finest level first, then the others in execution order. */
export function statementsOf(generated: GeneratedSql): SqlStatementView[] {
  const { sql, params, limit, sqlSha256 } = generated
  const others = generated.additionalStatements ?? []
  const main: SqlStatementView = { sql, params, limit, limitPurpose: TRUNCATION_CHECK, sqlSha256 }
  if (others.length === 0) return [main]
  return [
    { title: '最细一级（格子）', ...main },
    ...others.map((s) => ({
      title: levelTitle(s, others),
      sql: s.sql,
      params: s.params,
      limit: s.limit,
      limitPurpose: isColumnTotals(s) ? COLUMN_CHECK : TRUNCATION_CHECK,
      sqlSha256: s.sqlSha256,
    })),
  ]
}

type Level = Pick<GeneratedSqlStatement, 'rowDimensionCount' | 'bySeries'>

const isColumnTotals = (s: Level) => s.rowDimensionCount === 0 && s.bySeries

function levelTitle(s: Level, others: readonly Level[]): string {
  if (isColumnTotals(s)) return '列总计（也用来确定有哪些列）'
  // With column dimensions the column totals always run (`PivotOptions`).
  const hasColumns = others.some(isColumnTotals)
  if (s.rowDimensionCount === 0) return hasColumns ? '右下角总计' : '总计'
  const rows = `按前 ${s.rowDimensionCount} 个行维度`
  if (s.bySeries) return `小计（${rows}，分列）`
  if (!hasColumns) return `小计（${rows}）`
  // Subtotals without columns run only along with the row totals, which group by all rows.
  const allRows = Math.max(...others.filter((o) => !o.bySeries).map((o) => o.rowDimensionCount))
  return s.rowDimensionCount === allRows ? '行总计' : `小计的行总计（${rows}）`
}
