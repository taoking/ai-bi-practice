import type { Router } from 'vue-router'

export const LOGIN_PATH = '/login'

/**
 * 401 UNAUTHENTICATED handler (PRD §2.1): go to /login?redirect=<current full path>.
 * Only builds the parameter; the login page validates it with safeRedirect before use (#30).
 */
export function redirectToLogin(router: Router): void {
  const current = router.currentRoute.value
  if (current.path === LOGIN_PATH) return
  void router.replace({ path: LOGIN_PATH, query: { redirect: current.fullPath } })
}
