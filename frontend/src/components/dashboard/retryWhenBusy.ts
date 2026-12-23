// Automatic retry of a dashboard card's data request on 503 `QUERY_BUSY` (架构 §3.4, #475).
// The backend finishes the statements of cancelled requests, so after quick clicks the newest request
// can time out waiting for a connection although one is about to be free.
import { isApiError } from '../../api/errors'

/** Wait before each retry; up to half of it is added at random, so that cards do not retry together. */
const RETRY_DELAYS_MS = [1000, 3000]

/** Rejects with the abort reason (an `AbortError`) as soon as `signal` is aborted. */
function wait(ms: number, signal: AbortSignal): Promise<void> {
  return new Promise((resolve, reject) => {
    if (signal.aborted) {
      reject(signal.reason)
      return
    }
    const onAbort = () => {
      clearTimeout(timer)
      reject(signal.reason)
    }
    const timer = setTimeout(() => {
      signal.removeEventListener('abort', onAbort)
      resolve()
    }, ms)
    signal.addEventListener('abort', onAbort, { once: true })
  })
}

/**
 * Runs `request`, again after each `QUERY_BUSY` while retries are left and `canRetry` allows it.
 * Other errors, and the last `QUERY_BUSY`, are thrown as they are.
 */
export async function retryWhenBusy<T>(
  request: () => Promise<T>,
  signal: AbortSignal,
  canRetry: () => boolean,
): Promise<T> {
  for (const delay of RETRY_DELAYS_MS) {
    try {
      return await request()
    } catch (e) {
      if (!isApiError(e) || e.code !== 'QUERY_BUSY' || !canRetry()) throw e
    }
    await wait(delay * (1 + Math.random() / 2), signal)
  }
  return request()
}
