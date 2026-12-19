// Login and role guards (架构 §3.2, PRD §2.1, US-02, US-06) and 401 handling (架构 §3.3 step 6).
//
// Who sends the user to /login on a 401:
// - the guard itself, for routes that need a login and have no user: redirect = `to.fullPath`;
// - a 401 seen while a navigation is pending (e.g. a route guard fetching data): once that
//   navigation settles, redirect = its `to.fullPath`, not the page we are leaving;
// - any other 401 (a page's own request): redirectToLogin with the current route.
// The http hook therefore never navigates while a navigation is pending.
import type { RouteLocationNormalized, RouteLocationRaw, Router } from 'vue-router'
import { isApiError } from '../api/errors'
import { useAuthStore } from '../stores/auth'
import { handleApiError } from '../utils/handleError'
import { markErrorHandled } from '../utils/handledErrors'
import { safeRedirect } from '../utils/redirect'
import { redirectToLogin } from './loginRedirect'
import { FORBIDDEN_ROUTE, HOME_PATHS, HOME_ROUTE, LOGIN_ROUTE } from './routes'

export interface InstalledGuards {
  /** For setHttpHooks({ onUnauthenticated }): clears the auth store and goes to /login. */
  onUnauthenticated(): void
}

export function loginLocation(to: RouteLocationNormalized): RouteLocationRaw {
  return to.fullPath === '/'
    ? { name: LOGIN_ROUTE }
    : { name: LOGIN_ROUTE, query: { redirect: to.fullPath } }
}

/** The 403 page under the original URL: the guard does not change the address bar. */
function forbiddenLocation(to: RouteLocationNormalized): RouteLocationRaw {
  // `to.path` is percent-encoded and params get encoded again, so decode each segment first.
  const segments = to.path
    .slice(1)
    .split('/')
    .map((s) => {
      try {
        return decodeURIComponent(s)
      } catch {
        return s
      }
    })
  return { name: FORBIDDEN_ROUTE, params: { pathMatch: segments }, query: to.query, hash: to.hash }
}

/** Installs the guards. Must run before any other `beforeEach` so it sees every navigation first. */
export function installGuards(router: Router): InstalledGuards {
  let pending: RouteLocationNormalized | null = null
  let unauthenticatedWhilePending = false

  function settle(to: RouteLocationNormalized): void {
    if (!unauthenticatedWhilePending) return
    unauthenticatedWhilePending = false
    if (to.name === LOGIN_ROUTE) return
    void router.replace(loginLocation(to))
  }

  router.beforeEach(async (to) => {
    pending = to
    const auth = useAuthStore()
    try {
      // The redirect to login belongs to the same navigation. Avoid a second /me and toast.
      if (to.name !== LOGIN_ROUTE || !to.redirectedFrom) await auth.ensureLoaded()
    } catch (e) {
      // Backend unreachable: say so, then carry on as logged out.
      handleApiError(e)
    }
    // A 401 from /me above is handled right here, with this navigation's target.
    unauthenticatedWhilePending = false

    const user = auth.user
    if (to.name === LOGIN_ROUTE) {
      // US-02: already logged in → leave the login page (to `redirect` if it is safe, else home).
      return user ? safeRedirect(to.query.redirect) : true
    }
    if (to.meta.public) return true
    if (!user) return loginLocation(to)
    if (to.name === HOME_ROUTE) return HOME_PATHS[user.role]
    if (to.meta.roles && !to.meta.roles.includes(user.role)) return forbiddenLocation(to)
    return true
  })

  // Called for completed, aborted and cancelled navigations, not for ones that threw.
  router.afterEach((to, _from, failure) => {
    if (!failure) document.title = to.meta.title ?? 'BI'
    if (pending !== to) return
    pending = null
    settle(to)
  })

  // A guard or lazy component threw.
  router.onError((err: unknown, to: RouteLocationNormalized) => {
    if (pending === to) pending = null
    // router.push rejects with this same error; callers that do not catch it (el-menu)
    // must not get it shown again by the unhandledrejection handler.
    markErrorHandled(err)
    if (isApiError(err) && err.code === 'UNAUTHENTICATED') unauthenticatedWhilePending = true
    else handleApiError(err)
    settle(to)
  })

  return {
    onUnauthenticated() {
      useAuthStore().clear()
      if (pending) {
        unauthenticatedWhilePending = true
        return
      }
      redirectToLogin(router)
    },
  }
}
