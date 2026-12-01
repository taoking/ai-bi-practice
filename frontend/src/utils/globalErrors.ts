// Last-resort handlers for errors no caller caught (US-71).
import type { App, ComponentPublicInstance } from 'vue'
import { isAbortError, isApiError } from '../api/errors'
import { handleApiError } from './handleError'
import { isErrorHandled } from './handledErrors'

/**
 * Vue's errorHandler: ApiError → the US-71 toast; anything else → console with Vue's
 * `info` (where it happened, e.g. "setup function" or an error-reference URL in production).
 * Errors already shown (see handledErrors.ts) are dropped: e.g. `@click="router.push(...)"`
 * whose guard threw; router.onError has shown it and Vue catches the rejected promise.
 */
export function vueErrorHandler(
  err: unknown,
  _instance: ComponentPublicInstance | null,
  info: string,
): void {
  if (isAbortError(err) || isErrorHandled(err)) return
  if (isApiError(err)) {
    handleApiError(err)
    return
  }
  console.error(`Unhandled error (Vue: ${info})`, err)
}

/**
 * Promise rejections outside Vue (setTimeout callbacks, module top level, un-awaited calls).
 * ApiError gets the toast and the browser's own "Uncaught (in promise)" log is suppressed;
 * cancelled requests and errors already shown (see handledErrors.ts) are dropped; anything
 * else is left to the browser to log.
 */
export function onUnhandledRejection(event: PromiseRejectionEvent): void {
  const reason: unknown = event.reason
  if (isAbortError(reason) || isErrorHandled(reason)) {
    event.preventDefault()
    return
  }
  if (isApiError(reason)) {
    event.preventDefault()
    handleApiError(reason)
  }
}

/** Installs both. Returns a function that removes the window listener (for tests). */
export function installGlobalErrorHandlers(app: App, target: Window = window): () => void {
  app.config.errorHandler = vueErrorHandler
  target.addEventListener('unhandledrejection', onUnhandledRejection)
  return () => target.removeEventListener('unhandledrejection', onUnhandledRejection)
}
