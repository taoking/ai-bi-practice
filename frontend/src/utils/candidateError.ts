// What to show when loading filter candidate values fails (#416): the backend's message, which
// carries the database error code, plus the request ID, like a failed chart query (PRD §2.4).
import { isApiError } from '../api/errors'
import type { ChartError } from '../components/chart/ChartContainer.vue'

const PREFIX = '候选值加载失败'

/**
 * For ErrorNotice; `null` when there is nothing to show because http.ts already sent the user to
 * the login page. The backend masks SQL per role in `message`; `details` is never shown.
 */
export function describeCandidateError(e: unknown): ChartError | null {
  if (!isApiError(e)) {
    console.error('candidate values failed', e)
    return { message: PREFIX }
  }
  if (e.code === 'UNAUTHENTICATED') return null
  return { message: `${PREFIX}：${e.message}`, requestId: e.requestId }
}
