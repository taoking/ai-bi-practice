import { START_LOCATION, type Router } from 'vue-router'

export const LOGIN_PATH = '/login'

/**
 * 401 UNAUTHENTICATED outside a navigation (PRD §2.1): go to /login?redirect=<current full path>.
 * Only builds the parameter; the login page validates it with safeRedirect before use.
 *
 * Does nothing before the first navigation has finished: the current route is still
 * START_LOCATION (`/`), and the router guard of that navigation sends the user to /login
 * with the real target itself (router/guards.ts). Redirecting here too would race with it.
 */
export function redirectToLogin(router: Router): void {
  const current = router.currentRoute.value
  if (current === START_LOCATION) return
  if (current.path === LOGIN_PATH) return
  void router.replace({ path: LOGIN_PATH, query: { redirect: current.fullPath } })
}
