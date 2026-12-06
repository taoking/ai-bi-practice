// Parsing SQL dry-run and save errors into editor line highlights and user-facing messages
// (PRD US-19, US-33, US-34; openapi.yaml SqlParseErrorDetails, SqlNotAllowedDetails, QueryFailedDetails).
import { isApiError } from '../../api/errors'
import type { ErrorCode, SqlNotAllowedReason } from '../../api/types'

/** Maximum SQL length enforced by openapi.yaml `SqlText` and ADR-006 §四.1. */
export const SQL_MAX_LENGTH = 20000

export interface SqlErrorLocation {
  /** 1-based line number. */
  line: number
  /** 1-based column number, when available. */
  column?: number
}

export interface SqlErrorInfo {
  code?: ErrorCode
  message: string
  /** Supplemental explanation derived from structured `details` or `fieldErrors`. */
  detail?: string
  requestId?: string
  location?: SqlErrorLocation
  reason?: SqlNotAllowedReason
  forbiddenFunction?: string
  dbCode?: string
}

/** Human-readable Chinese explanations for every `SqlNotAllowedReason` in openapi.yaml. */
export const SQL_NOT_ALLOWED_REASON_LABELS: Readonly<Record<SqlNotAllowedReason, string>> = {
  TOO_LONG: `SQL 长度超过 ${SQL_MAX_LENGTH} 字符上限`,
  MULTIPLE_STATEMENTS: '仅允许执行单条 SELECT 语句，请移除多余分号或语句',
  NOT_SELECT: '仅允许只读 SELECT 语句（支持 WITH、UNION）',
  FORBIDDEN_CLAUSE: '不允许使用 INTO 或加锁子句（如 FOR UPDATE / FOR SHARE）',
  UNSUPPORTED_SYNTAX: '包含不支持的 SQL 写法（如注释、反斜杠、$、? 或带前缀的字符串）',
  FORBIDDEN_NODE: '包含不允许的 SQL 语法结构',
  FUNCTION_NOT_ALLOWED: '使用了不在安全白名单内的函数',
  TABLE_SCHEMA_REQUIRED: 'PostgreSQL 表名必须带 schema 前缀（如 schema.table）',
  SYSTEM_SCHEMA_FORBIDDEN: '不允许查询系统 schema 下的表或视图',
}

function isPositiveInt(v: unknown): v is number {
  return typeof v === 'number' && Number.isInteger(v) && v >= 1
}

function readRecord(v: unknown): Record<string, unknown> | null {
  return typeof v === 'object' && v !== null ? (v as Record<string, unknown>) : null
}

function isSqlNotAllowedReason(v: unknown): v is SqlNotAllowedReason {
  return typeof v === 'string' && v in SQL_NOT_ALLOWED_REASON_LABELS
}

/**
 * Converts a 1-based character offset (such as PostgreSQL `QueryFailedDetails.position`) into a
 * 1-based `{ line, column }` location in `sql`.
 */
export function positionToLineColumn(sql: string, position: number): SqlErrorLocation | undefined {
  if (!sql || !isPositiveInt(position)) return undefined
  const limit = Math.min(position - 1, sql.length)
  let line = 1
  let column = 1
  for (let i = 0; i < limit; i += 1) {
    if (sql[i] === '\n') {
      line += 1
      column = 1
    } else if (sql[i] === '\r') {
      if (i + 1 < limit && sql[i + 1] === '\n') {
        i += 1
      }
      line += 1
      column = 1
    } else {
      column += 1
    }
  }
  return { line, column }
}

/** Formats a 1-based error location into a concise Chinese label (`第 3 行，第 12 列` or `第 3 行`). */
export function formatErrorLocation(location: SqlErrorLocation): string {
  return location.column ? `第 ${location.line} 行，第 ${location.column} 列` : `第 ${location.line} 行`
}

function locationFromRecord(record: Record<string, unknown> | null, sql?: string): SqlErrorLocation | undefined {
  if (!record) return undefined
  const line = isPositiveInt(record.line) ? record.line : undefined
  const column = isPositiveInt(record.column) ? record.column : undefined
  if (line !== undefined) {
    return column !== undefined ? { line, column } : { line }
  }
  const position = isPositiveInt(record.position) ? record.position : undefined
  if (position !== undefined && sql) {
    return positionToLineColumn(sql, position)
  }
  return undefined
}

function isSqlErrorInfo(v: unknown): v is SqlErrorInfo {
  const rec = readRecord(v)
  return rec !== null && typeof rec.message === 'string' && !(v instanceof Error)
}

/**
 * Normalizes an API error (or pre-built `SqlErrorInfo` / generic `Error`) into a structured
 * `SqlErrorInfo` with optional 1-based line/column highlight location.
 */
export function extractSqlError(error: unknown, sql?: string): SqlErrorInfo | null {
  if (error === null || error === undefined) return null

  if (isApiError(error)) {
    const details = readRecord(error.details)
    const base: SqlErrorInfo = {
      code: error.code,
      message: error.message || 'SQL 执行失败',
      ...(error.requestId ? { requestId: error.requestId } : {}),
    }

    switch (error.code) {
      case 'SQL_PARSE_ERROR': {
        const location = locationFromRecord(details, sql)
        return {
          ...base,
          ...(location ? { location } : {}),
        }
      }

      case 'SQL_NOT_ALLOWED': {
        const reason = isSqlNotAllowedReason(details?.reason) ? details.reason : undefined
        const forbiddenFunction = typeof details?.function === 'string' && details.function ? details.function : undefined
        const location = locationFromRecord(details, sql)
        let detail: string | undefined
        if (reason === 'FUNCTION_NOT_ALLOWED' && forbiddenFunction) {
          detail = `不允许调用函数「${forbiddenFunction}」`
        } else if (reason) {
          detail = SQL_NOT_ALLOWED_REASON_LABELS[reason]
        }
        return {
          ...base,
          ...(location ? { location } : {}),
          ...(reason ? { reason } : {}),
          ...(forbiddenFunction ? { forbiddenFunction } : {}),
          ...(detail && !base.message.includes(detail) ? { detail } : {}),
        }
      }

      case 'QUERY_FAILED': {
        const dbCode = typeof details?.dbCode === 'string' && details.dbCode ? details.dbCode : undefined
        const location = locationFromRecord(details, sql)
        return {
          ...base,
          ...(location ? { location } : {}),
          ...(dbCode ? { dbCode, detail: `数据库错误码：${dbCode}` } : {}),
        }
      }

      case 'QUERY_TIMEOUT': {
        const timeoutSeconds = isPositiveInt(details?.timeoutSeconds) ? details.timeoutSeconds : undefined
        return {
          ...base,
          ...(timeoutSeconds ? { detail: `查询已超过 ${timeoutSeconds} 秒限制并被取消` } : {}),
        }
      }

      case 'VALIDATION_FAILED': {
        const sqlFieldMessages = error.fieldErrors
          .filter((fe) => fe.field === 'sql')
          .map((fe) => fe.message)
        return {
          ...base,
          ...(sqlFieldMessages.length > 0 ? { detail: sqlFieldMessages.join('；') } : {}),
        }
      }

      default:
        return base
    }
  }

  if (isSqlErrorInfo(error)) {
    const location =
      error.location && isPositiveInt(error.location.line)
        ? {
            line: error.location.line,
            ...(isPositiveInt(error.location.column) ? { column: error.location.column } : {}),
          }
        : undefined
    return {
      ...error,
      ...(location ? { location } : { location: undefined }),
    }
  }

  if (error instanceof Error) {
    return { message: error.message || 'SQL 执行失败' }
  }

  if (typeof error === 'string' && error.trim()) {
    return { message: error }
  }

  return { message: 'SQL 执行失败' }
}
