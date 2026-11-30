import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '../../../api/errors'
import type { HandleErrorOptions } from '../../../utils/handleError'
import { LAST_ADMIN_MESSAGE, handleUserError } from '../userErrors'

const { handleApiError, showErrorToast } = vi.hoisted(() => ({
  handleApiError: vi.fn(),
  showErrorToast: vi.fn(),
}))
vi.mock('../../../utils/handleError', () => ({ handleApiError, showErrorToast }))

beforeEach(() => {
  handleApiError.mockReset()
  showErrorToast.mockReset()
})

describe('handleUserError (US-05)', () => {
  it('LAST_ADMIN: explains, keeping the request ID', () => {
    handleUserError(new ApiError(409, { code: 'LAST_ADMIN', message: 'x', requestId: 'r-1' }))
    expect(showErrorToast).toHaveBeenCalledWith({ message: LAST_ADMIN_MESSAGE, requestId: 'r-1' })
    expect(handleApiError).not.toHaveBeenCalled()
  })

  it('SELF_OPERATION outside a form: the field message ("不能对自己执行此操作") as a toast', () => {
    const err = new ApiError(400, {
      code: 'VALIDATION_FAILED',
      message: '请求参数不合法',
      requestId: 'r-2',
      fieldErrors: [{ field: 'id', code: 'SELF_OPERATION', message: '不能对自己执行此操作' }],
    })
    handleApiError.mockImplementation((e: ApiError, options: HandleErrorOptions) =>
      options.onFieldErrors?.({ id: '不能对自己执行此操作' }, e),
    )

    handleUserError(err)

    expect(showErrorToast).toHaveBeenCalledWith({ message: '不能对自己执行此操作', requestId: 'r-2' })
  })

  it('in a form, field errors go to the form', () => {
    const onFieldErrors = vi.fn()
    const err = new ApiError(400, { code: 'VALIDATION_FAILED', message: 'x' })
    handleUserError(err, { onFieldErrors })
    expect(handleApiError).toHaveBeenCalledWith(err, { onFieldErrors })
  })

  it('anything else goes to handleApiError (VERSION_CONFLICT → conflict dialog)', () => {
    const err = new ApiError(409, { code: 'VERSION_CONFLICT', message: 'x' })
    handleUserError(err)
    expect(handleApiError).toHaveBeenCalledWith(err, expect.anything())
    expect(showErrorToast).not.toHaveBeenCalled()
  })
})
