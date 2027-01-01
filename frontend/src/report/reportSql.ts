// A `ReportSql` as the "查看 SQL" dialog of reports lists it (PRD US-94, 架构 §3.9).
import type { ApiError } from '../api/errors'
import type { ReportSql, ReportSqlCell, ReportSqlSource, ReportSqlStatement } from '../api/types'
import type { SqlStatementView } from '../components/chart/sqlStatements'
import { cellLabel } from './gridModel'
import { classifyReportError } from './renderError'

export interface ReportStatementView {
  /** For `SqlStatement`. */
  view: SqlStatementView & { title: string }
  cells: string
  groups: string
}

export interface ReportSqlSourceView {
  source: ReportSqlSource
  statements: ReportStatementView[]
}

const KIND_LABELS: Readonly<Record<ReportSqlStatement['kind'], string>> = {
  AGGREGATES: '汇总',
  DETAIL: '明细',
  UNIQUE_VALUE: '取唯一值',
}

const places = (cells: readonly ReportSqlCell[]) => cells.map((c) => cellLabel(c.row, c.column)).join('、')

/** Numbered through all sources, so that every title in the dialog is another one. */
export function sourcesOf({ limit, sources }: ReportSql): ReportSqlSourceView[] {
  let number = 0
  return sources.map((source) => ({
    source,
    statements: source.statements.map((s) => ({
      view: {
        title: `语句 ${++number}：${KIND_LABELS[s.kind]}`,
        sql: s.sql,
        params: s.params,
        limit,
        limitPurpose: '多读到一行就报错，不截断',
        sqlSha256: s.sqlSha256,
      },
      cells: places(s.cells) || '无，只用来取分组有哪些值',
      groups: places(s.groupCells) || (s.kind === 'AGGREGATES' ? '无，整份合计' : '无'),
    })),
  }))
}

/** One line per alignment query: its group cell and the sources it brings together. */
export function alignmentLines({ sources, alignments }: ReportSql): string[] {
  const names = new Map(sources.map((s) => [s.sourceId, s.name]))
  return alignments.map(
    ({ groupCell, sourceIds }) =>
      `${places([groupCell])}：来源${sourceIds.map((id) => `「${names.get(id) ?? id}」`).join('、')}`,
  )
}

/** What the backend says beyond the message: wrong parameter values, or all problems of the template. */
export function reportSqlErrorDetails(error: ApiError): string[] {
  const problems = classifyReportError(error)?.problems ?? []
  return [...error.fieldErrors, ...problems].map((p) => p.message).filter((message) => message !== error.message)
}
