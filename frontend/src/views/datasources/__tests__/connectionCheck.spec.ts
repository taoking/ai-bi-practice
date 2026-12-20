import { describe, expect, it } from 'vitest'
import { ApiError } from '../../../api/errors'
import {
  authFailedResult,
  readOnlyResult,
  readerDatasource,
  writableResult,
  writerDatasource,
  writerFindings,
} from '../../../test/fixtures/datasources'
import { fromSaveError, fromTestResult } from '../connectionCheck'
import { defaultPort, needsRiskAcknowledgement, privilegeSummary } from '../labels'

describe('fromTestResult (US-11)', () => {
  it('success keeps version and privilege', () => {
    expect(fromTestResult(readOnlyResult)).toEqual({
      kind: 'connected',
      source: 'test',
      serverVersion: 'PostgreSQL 17.2',
      privilege: { level: 'READ_ONLY', findings: [] },
    })
    expect(fromTestResult(writableResult)).toMatchObject({ privilege: { level: 'WRITABLE', findings: writerFindings } })
  })

  it('success without a privilege report counts as UNKNOWN', () => {
    expect(fromTestResult({ success: true })).toMatchObject({ kind: 'connected', privilege: { level: 'UNKNOWN' } })
  })

  it('failure keeps reason and message', () => {
    expect(fromTestResult(authFailedResult)).toEqual({
      kind: 'failed',
      source: 'test',
      reason: 'AUTH_FAILED',
      message: '用户名或密码错误',
    })
    expect(fromTestResult({ success: false })).toMatchObject({ kind: 'failed', reason: 'OTHER' })
  })
})

describe('fromSaveError (US-10～12)', () => {
  it('DATASOURCE_CONNECTION_FAILED → failed with details.reason', () => {
    const e = new ApiError(422, { code: 'DATASOURCE_CONNECTION_FAILED', message: '超时', details: { reason: 'TIMEOUT' } })
    expect(fromSaveError(e)).toEqual({ kind: 'failed', source: 'save', reason: 'TIMEOUT', message: '超时' })
  })

  it('keeps VENDOR_MISMATCH on rejected saves', () => {
    const e = new ApiError(422, {
      code: 'DATASOURCE_CONNECTION_FAILED',
      message: '类型不匹配',
      details: { reason: 'VENDOR_MISMATCH' },
    })
    expect(fromSaveError(e)).toMatchObject({ kind: 'failed', source: 'save', reason: 'VENDOR_MISMATCH' })
  })

  it('an unknown reason falls back to OTHER', () => {
    const e = new ApiError(422, {
      code: 'DATASOURCE_CONNECTION_FAILED',
      message: 'x',
      details: { reason: 'NEW_REASON' } as never,
    })
    expect(fromSaveError(e)).toMatchObject({ reason: 'OTHER' })
  })

  it('DATASOURCE_TARGET_FORBIDDEN → failed TARGET_FORBIDDEN', () => {
    const e = new ApiError(422, { code: 'DATASOURCE_TARGET_FORBIDDEN', message: '不允许连接此数据源目标' })
    expect(fromSaveError(e)).toMatchObject({ kind: 'failed', reason: 'TARGET_FORBIDDEN', message: '不允许连接此数据源目标' })
  })

  it('SUPERUSER and WRITE_RISK → connected with the details as privilege', () => {
    const details = { level: 'WRITABLE' as const, findings: writerFindings }
    expect(
      fromSaveError(new ApiError(422, { code: 'DATASOURCE_WRITE_RISK_UNACKNOWLEDGED', message: 'x', details })),
    ).toEqual({ kind: 'connected', source: 'save', privilege: details })
    expect(
      fromSaveError(new ApiError(422, { code: 'DATASOURCE_SUPERUSER_FORBIDDEN', message: 'x' })),
    ).toMatchObject({ privilege: { level: 'SUPERUSER', findings: [] } })
  })

  it('other errors are not connection results', () => {
    expect(fromSaveError(new ApiError(409, { code: 'DUPLICATE_NAME', message: 'x' }))).toBeNull()
    expect(fromSaveError(new Error('x'))).toBeNull()
  })
})

describe('labels', () => {
  it('only WRITABLE and UNKNOWN need the risk acknowledgement', () => {
    expect(needsRiskAcknowledgement('WRITABLE')).toBe(true)
    expect(needsRiskAcknowledgement('UNKNOWN')).toBe(true)
    expect(needsRiskAcknowledgement('READ_ONLY')).toBe(false)
    expect(needsRiskAcknowledgement('SUPERUSER')).toBe(false)
  })

  it('list summary says "只读" or "有写权限，已确认风险"', () => {
    expect(privilegeSummary(readerDatasource)).toBe('只读')
    expect(privilegeSummary(writerDatasource)).toBe('有写权限，已确认风险')
  })

  it('default ports by type', () => {
    expect(defaultPort('POSTGRESQL')).toBe(5432)
    expect(defaultPort('MYSQL')).toBe(3306)
    expect(defaultPort('MARIADB')).toBe(3306)
  })
})
