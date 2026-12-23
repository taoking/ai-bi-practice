// Automatic retry of a dashboard card's data request on 503 `QUERY_BUSY` (架构 §3.4, #475).
// The backend finishes the statements of cancelled requests, so after quick clicks the newest request
// can time out waiting for a connection although one is about to be free.
import { isApiError } from '../../api/errors'

/** Wait before each retry; up to half of it is added at random, so that cards do not retry together. */
const RETRY_DELAYS_MS = [1000, 3000]

/** Resolves after `ms`, or as soon as `signal` is aborted. */
function wait(ms: number, signal: AbortSignal): Promise<void> {
  return new Promise((resolve) => {
    const done = () => {
      clearTimeout(timer)
      signal.removeEventListener('abort', done)
      resolve()
    }
    const timer = setTimeout(done, ms)
    signal.addEventListener('abort', done)
  })
}

/**
 * Runs `request`, again after each `QUERY_BUSY` while retries are left. Aborting `stop` ends a wait at once and
 * prevents further retries; it does not cancel a request that is already running.
 * Other errors, and the `QUERY_BUSY` that is not retried, are thrown as they are.
 */
export async function retryWhenBusy<T>(request: () => Promise<T>, stop: AbortSignal): Promise<T> {
  for (const delay of RETRY_DELAYS_MS) {
    try {
      return await request()
    } catch (e) {
      if (!isApiError(e) || e.code !== 'QUERY_BUSY' || stop.aborted) throw e
      await wait(delay * (1 + Math.random() / 2), stop)
      if (stop.aborted) throw e
    }
  }
  return request()
}
