import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createApp } from 'vue'
import { ApiError } from '../../api/errors'
import { installGlobalErrorHandlers, onUnhandledRejection, vueErrorHandler } from '../globalErrors'
import { isErrorHandled, markErrorHandled } from '../handledErrors'

const { handleApiError } = vi.hoisted(() => ({ handleApiError: vi.fn() }))
vi.mock('../handleError', () => ({ handleApiError }))

const apiError = () => new ApiError(409, { code: 'DUPLICATE_NAME', message: 'x' })
const abortError = () => new DOMException('aborted', 'AbortError')

function rejection(reason: unknown): PromiseRejectionEvent {
  // jsdom has no PromiseRejectionEvent constructor; an Event with `reason` is enough here.
  const event = new Event('unhandledrejection', { cancelable: true }) as PromiseRejectionEvent
  Object.defineProperty(event, 'reason', { value: reason })
  return event
}

let consoleError: ReturnType<typeof vi.spyOn>

beforeEach(() => {
  handleApiError.mockReset()
  consoleError = vi.spyOn(console, 'error').mockImplementation(() => undefined)
})

afterEach(() => {
  vi.restoreAllMocks()
})

describe('vueErrorHandler', () => {
  it('shows ApiError the US-71 way', () => {
    const err = apiError()
    vueErrorHandler(err, null, 'setup function')
    expect(handleApiError).toHaveBeenCalledWith(err)
    expect(consoleError).not.toHaveBeenCalled()
  })

  it("logs other errors with Vue's info", () => {
    const err = new TypeError('x is undefined')
    vueErrorHandler(err, null, 'render function')
    expect(consoleError).toHaveBeenCalledWith('Unhandled error (Vue: render function)', err)
    expect(handleApiError).not.toHaveBeenCalled()
  })

  it('ignores aborted requests', () => {
    vueErrorHandler(abortError(), null, 'watcher callback')
    expect(handleApiError).not.toHaveBeenCalled()
    expect(consoleError).not.toHaveBeenCalled()
  })

  // PR #61 review: `@click="router.push(...)"` whose guard threw reaches Vue's handler too.
  it('drops errors already shown (router.onError)', () => {
    const err = apiError()
    markErrorHandled(err)
    vueErrorHandler(err, null, 'component event handler')
    const other = new TypeError('shown elsewhere')
    markErrorHandled(other)
    vueErrorHandler(other, null, 'component event handler')
    expect(handleApiError).not.toHaveBeenCalled()
    expect(consoleError).not.toHaveBeenCalled()
  })
})

describe('onUnhandledRejection', () => {
  it('shows ApiError and suppresses the browser log', () => {
    const err = apiError()
    const event = rejection(err)
    onUnhandledRejection(event)
    expect(handleApiError).toHaveBeenCalledWith(err)
    expect(event.defaultPrevented).toBe(true)
  })

  it('drops aborted requests silently', () => {
    const event = rejection(abortError())
    onUnhandledRejection(event)
    expect(handleApiError).not.toHaveBeenCalled()
    expect(event.defaultPrevented).toBe(true)
  })

  it('leaves other rejections to the browser', () => {
    const event = rejection(new Error('bug'))
    onUnhandledRejection(event)
    expect(handleApiError).not.toHaveBeenCalled()
    expect(event.defaultPrevented).toBe(false)
  })
})

describe('installGlobalErrorHandlers', () => {
  it('sets the Vue handler and listens on window until removed', () => {
    const app = createApp({ render: () => null })
    const remove = installGlobalErrorHandlers(app, window)
    expect(app.config.errorHandler).toBe(vueErrorHandler)

    const err = apiError()
    window.dispatchEvent(rejection(err))
    expect(handleApiError).toHaveBeenCalledWith(err)

    remove()
    window.dispatchEvent(rejection(apiError()))
    expect(handleApiError).toHaveBeenCalledOnce()
  })
})

describe('errors already shown (handledErrors.ts)', () => {
  it('drops a rejection whose error was marked as handled', () => {
    const err = apiError()
    markErrorHandled(err)
    const event = rejection(err)
    onUnhandledRejection(event)
    expect(handleApiError).not.toHaveBeenCalled()
    expect(event.defaultPrevented).toBe(true)
  })

  it('ignores primitives', () => {
    markErrorHandled('x')
    expect(isErrorHandled('x')).toBe(false)
    expect(isErrorHandled(null)).toBe(false)
  })
})
