import { afterEach, describe, expect, it, vi } from 'vitest'
import { ApiError, backendUnavailable } from '../../api/errors'
import { describeCandidateError } from '../candidateError'

afterEach(() => vi.restoreAllMocks())

describe('describeCandidateError (#416)', () => {
  it('keeps the backend message and request ID, and never adds anything from details', () => {
    const e = new ApiError(422, {
      code: 'SQL_NOT_ALLOWED',
      message: 'SQL 数据集的查询语句没有通过安全校验，请联系管理员处理',
      requestId: 'req-1',
      details: { reason: 'pg_sleep', line: 3, column: 8 } as unknown as ApiError['details'],
    })
    expect(describeCandidateError(e)).toEqual({
      message: '候选值加载失败：SQL 数据集的查询语句没有通过安全校验，请联系管理员处理',
      requestId: 'req-1',
    })
  })

  it('leaves the request ID out when there was no response', () => {
    expect(describeCandidateError(backendUnavailable())).toEqual({
      message: '候选值加载失败：无法连接服务器',
      requestId: undefined,
    })
  })

  it('returns null for UNAUTHENTICATED (http.ts goes to the login page)', () => {
    expect(describeCandidateError(new ApiError(401, { code: 'UNAUTHENTICATED', message: '未登录' }))).toBeNull()
  })

  it('logs an unexpected error and shows only the general message', () => {
    const log = vi.spyOn(console, 'error').mockImplementation(() => undefined)
    expect(describeCandidateError(new TypeError('boom'))).toEqual({ message: '候选值加载失败' })
    expect(log).toHaveBeenCalledOnce()
  })
})
