import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import type { VNode } from 'vue'
import { ApiError } from '../../api/errors'
import type { ErrorCode, FieldError } from '../../api/types'
import { ERROR_TOAST_DURATION_MS, handleApiError, setReferencesHandler, setVersionConflictHandler } from '../handleError'

const { messageError } = vi.hoisted(() => ({ messageError: vi.fn() }))

vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessage: { error: messageError },
}))

function apiError(code: ErrorCode, fieldErrors?: FieldError[]): ApiError {
  return new ApiError(400, { code, message: `msg ${code}`, requestId: 'req-1', fieldErrors })
}

/** Renders the VNode passed to ElMessage.error and returns its text. */
function toastText(): string {
  const options = messageError.mock.calls[0][0] as { message: VNode }
  return mount({ render: () => options.message }).text()
}

beforeEach(() => {
  messageError.mockReset()
})

afterEach(() => {
  vi.restoreAllMocks()
})

describe('handleApiError (US-71)', () => {
  it('shows message and request ID in a closable toast for ordinary errors', () => {
    handleApiError(apiError('FORBIDDEN'))
    expect(messageError).toHaveBeenCalledOnce()
    expect(messageError.mock.calls[0][0]).toMatchObject({
      duration: ERROR_TOAST_DURATION_MS,
      showClose: true,
    })
    expect(toastText()).toContain('msg FORBIDDEN')
    expect(toastText()).toContain('req-1')
  })

  it('shows "无法连接服务器" for BACKEND_UNAVAILABLE without a request ID', () => {
    handleApiError(new ApiError(0, { code: 'BACKEND_UNAVAILABLE', message: '无法连接服务器' }))
    expect(toastText()).toContain('无法连接服务器')
    expect(toastText()).not.toContain('请求 ID')
  })

  it('stays silent for UNAUTHENTICATED (http.ts already redirected)', () => {
    handleApiError(apiError('UNAUTHENTICATED'))
    expect(messageError).not.toHaveBeenCalled()
  })

  it('ignores aborted requests', () => {
    handleApiError(new DOMException('aborted', 'AbortError'))
    expect(messageError).not.toHaveBeenCalled()
  })

  it('logs non-API errors without a toast', () => {
    const log = vi.spyOn(console, 'error').mockImplementation(() => undefined)
    const bug = new Error('bug')
    handleApiError(bug)
    expect(log).toHaveBeenCalledWith(bug)
    expect(messageError).not.toHaveBeenCalled()
  })

  describe('VALIDATION_FAILED', () => {
    const fieldErrors: FieldError[] = [{ field: 'name', code: 'REQUIRED', message: '必填' }]

    it('hands field errors to the form instead of a toast', () => {
      const onFieldErrors = vi.fn()
      const err = apiError('VALIDATION_FAILED', fieldErrors)
      handleApiError(err, { onFieldErrors })
      expect(onFieldErrors).toHaveBeenCalledWith({ name: '必填' }, err)
      expect(messageError).not.toHaveBeenCalled()
    })

    it('falls back to a toast when the caller has no form', () => {
      handleApiError(apiError('VALIDATION_FAILED', fieldErrors))
      expect(messageError).toHaveBeenCalledOnce()
    })

    it('falls back to a toast when there are no field errors', () => {
      const onFieldErrors = vi.fn()
      handleApiError(apiError('VALIDATION_FAILED'), { onFieldErrors })
      expect(onFieldErrors).not.toHaveBeenCalled()
      expect(messageError).toHaveBeenCalledOnce()
    })
  })

  describe('VERSION_CONFLICT hook (#32)', () => {
    it('goes to the registered handler', () => {
      const handler = vi.fn()
      const unregister = setVersionConflictHandler(handler)
      const err = apiError('VERSION_CONFLICT')
      handleApiError(err)
      expect(handler).toHaveBeenCalledWith(err)
      expect(messageError).not.toHaveBeenCalled()
      unregister()
    })

    it('falls back to a toast when nothing is registered', () => {
      const unregister = setVersionConflictHandler(vi.fn())
      unregister()
      handleApiError(apiError('VERSION_CONFLICT'))
      expect(messageError).toHaveBeenCalledOnce()
    })

    it('unregistering a stale handler keeps the newer one', () => {
      const first = vi.fn()
      const second = vi.fn()
      const unregisterFirst = setVersionConflictHandler(first)
      const unregisterSecond = setVersionConflictHandler(second)
      unregisterFirst()
      handleApiError(apiError('VERSION_CONFLICT'))
      expect(second).toHaveBeenCalledOnce()
      expect(first).not.toHaveBeenCalled()
      unregisterSecond()
    })
  })

  describe('RESOURCE_IN_USE / DATASET_FIELD_IN_USE hook (#185, 架构 §3.3)', () => {
    it.each(['RESOURCE_IN_USE', 'DATASET_FIELD_IN_USE'] as const)('%s goes to the registered handler', (code) => {
      const handler = vi.fn()
      const unregister = setReferencesHandler(handler)
      const err = apiError(code)
      handleApiError(err)
      expect(handler).toHaveBeenCalledWith(err)
      expect(messageError).not.toHaveBeenCalled()
      unregister()
    })

    it('falls back to a toast when nothing is registered', () => {
      const unregister = setReferencesHandler(vi.fn())
      unregister()
      handleApiError(apiError('RESOURCE_IN_USE'))
      expect(messageError).toHaveBeenCalledOnce()
    })
  })
})
