import { describe, expect, it } from 'vitest'
import { ApiError } from '../../../api/errors'
import type { SqlNotAllowedReason } from '../../../api/types'
import {
  extractSqlError,
  formatErrorLocation,
  positionToLineColumn,
  SQL_NOT_ALLOWED_REASON_LABELS,
} from '../sqlError'

describe('sqlError: positionToLineColumn', () => {
  it('maps 1-based character offsets across LF and CRLF lines', () => {
    const sql = 'SELECT a\nFROM sample.missing\nWHERE id = 1'
    expect(positionToLineColumn(sql, 1)).toEqual({ line: 1, column: 1 })
    expect(positionToLineColumn(sql, 8)).toEqual({ line: 1, column: 8 })
    expect(positionToLineColumn(sql, 10)).toEqual({ line: 2, column: 1 })
    expect(positionToLineColumn(sql, 15)).toEqual({ line: 2, column: 6 })
    expect(positionToLineColumn(sql, 30)).toEqual({ line: 3, column: 1 })

    const crlf = 'SELECT a\r\nFROM t'
    expect(positionToLineColumn(crlf, 11)).toEqual({ line: 2, column: 1 })
  })

  it('returns undefined for invalid positions or empty SQL', () => {
    expect(positionToLineColumn('', 1)).toBeUndefined()
    expect(positionToLineColumn('SELECT 1', 0)).toBeUndefined()
    expect(positionToLineColumn('SELECT 1', -3)).toBeUndefined()
    expect(positionToLineColumn('SELECT 1', 1.5)).toBeUndefined()
  })
})

describe('sqlError: extractSqlError', () => {
  it('extracts line and column from SQL_PARSE_ERROR', () => {
    const err = new ApiError(422, {
      code: 'SQL_PARSE_ERROR',
      message: 'SQL 语法错误',
      requestId: 'req-parse-1',
      details: { line: 3, column: 12 },
    })

    const info = extractSqlError(err)
    expect(info).toEqual({
      code: 'SQL_PARSE_ERROR',
      message: 'SQL 语法错误',
      requestId: 'req-parse-1',
      location: { line: 3, column: 12 },
    })
    expect(formatErrorLocation(info!.location!)).toBe('第 3 行，第 12 列')
  })

  it('extracts reason, forbidden function, and location from SQL_NOT_ALLOWED', () => {
    const fnErr = new ApiError(422, {
      code: 'SQL_NOT_ALLOWED',
      message: 'SQL 不满足安全要求',
      requestId: 'req-fn',
      details: { reason: 'FUNCTION_NOT_ALLOWED', function: 'pg_sleep', line: 2, column: 8 },
    })
    expect(extractSqlError(fnErr)).toEqual({
      code: 'SQL_NOT_ALLOWED',
      message: 'SQL 不满足安全要求',
      requestId: 'req-fn',
      reason: 'FUNCTION_NOT_ALLOWED',
      forbiddenFunction: 'pg_sleep',
      location: { line: 2, column: 8 },
      detail: '不允许调用函数「pg_sleep」',
    })

    const reasons = Object.keys(SQL_NOT_ALLOWED_REASON_LABELS) as SqlNotAllowedReason[]
    for (const reason of reasons) {
      const err = new ApiError(422, {
        code: 'SQL_NOT_ALLOWED',
        message: '不允许执行',
        details: { reason },
      })
      const parsed = extractSqlError(err)
      expect(parsed?.reason).toBe(reason)
      expect(parsed?.detail).toBe(SQL_NOT_ALLOWED_REASON_LABELS[reason])
    }
  })

  it('extracts line directly or derives line from PG position for QUERY_FAILED', () => {
    const withLine = new ApiError(502, {
      code: 'QUERY_FAILED',
      message: 'column "bad_col" does not exist',
      requestId: 'req-qf-1',
      details: { dbCode: '42703', line: 2 },
    })
    expect(extractSqlError(withLine)).toEqual({
      code: 'QUERY_FAILED',
      message: 'column "bad_col" does not exist',
      requestId: 'req-qf-1',
      dbCode: '42703',
      detail: '数据库错误码：42703',
      location: { line: 2 },
    })
    expect(formatErrorLocation({ line: 2 })).toBe('第 2 行')

    const sql = 'SELECT\n  bad_col\nFROM sample.products'
    const withPos = new ApiError(502, {
      code: 'QUERY_FAILED',
      message: 'column "bad_col" does not exist',
      details: { dbCode: '42703', position: 10 },
    })
    expect(extractSqlError(withPos, sql)?.location).toEqual({ line: 2, column: 3 })
  })

  it('extracts sql field error from VALIDATION_FAILED and timeout from QUERY_TIMEOUT', () => {
    const valErr = new ApiError(400, {
      code: 'VALIDATION_FAILED',
      message: '参数校验失败',
      fieldErrors: [{ field: 'sql', code: 'COLUMN_NAME_INVALID', message: '存在重复列名，请使用 AS 指定别名' }],
    })
    expect(extractSqlError(valErr)?.detail).toBe('存在重复列名，请使用 AS 指定别名')

    const timeoutErr = new ApiError(504, {
      code: 'QUERY_TIMEOUT',
      message: '查询超时',
      details: { timeoutSeconds: 30 },
    })
    expect(extractSqlError(timeoutErr)?.detail).toBe('查询已超过 30 秒限制并被取消')
  })

  it('handles null, generic Error, string, and pre-parsed SqlErrorInfo', () => {
    expect(extractSqlError(null)).toBeNull()
    expect(extractSqlError(undefined)).toBeNull()
    expect(extractSqlError(new Error('network down'))).toEqual({ message: 'network down' })
    expect(extractSqlError('自定义错误')).toEqual({ message: '自定义错误' })
    expect(extractSqlError({ message: '已解析', location: { line: 4 } })).toEqual({
      message: '已解析',
      location: { line: 4 },
    })
  })
})
