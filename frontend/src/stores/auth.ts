// Current user, login / logout, and the permission matrix (架构 §3.4, PRD §1, US-03, US-06).
import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import * as authApi from '../api/endpoints/auth'
import { isApiError } from '../api/errors'
import { fetchCsrfToken } from '../api/http'
import type { CurrentUser, Id, Role } from '../api/types'
import { FALLBACK_TIME_ZONE } from '../utils/serverTimeZone'

export const ROLE_LABELS: Record<Role, string> = {
  ADMIN: '管理员',
  EDITOR: '编辑者',
  VIEWER: '查看者',
}

/**
 * Everything a page may ask `can()` about. One entry per row (or part of a row) of the
 * PRD §1 matrix; the comment names the operations it covers.
 */
export type Action =
  | 'user.manage' // list, create, edit, reset password, enable / disable, delete users
  | 'datasource.view' // list, detail (no password), schema tree, table preview
  | 'datasource.manage' // create, edit, delete, test connection, sync metadata, usage grants (US-95)
  | 'dataset.view' // list, detail, preview, field values
  | 'dataset.create' // create a single-table dataset
  | 'dataset.sql' // create a SQL dataset, change its SQL, dry run
  | 'dataset.edit' // rename, edit field metadata (owner rule)
  | 'dataset.delete' // (owner rule)
  | 'chart.view' // list, view, data of a saved chart
  | 'chart.create'
  | 'chart.preview' // editor live query of an unsaved spec
  | 'chart.viewSql' // generated SQL, any owner's chart (US-94)
  | 'chart.viewSqlOfSqlDataset' // same, when the chart is on a SQL dataset (US-33)
  | 'chart.edit' // (owner rule)
  | 'chart.delete' // (owner rule)
  | 'chart.visibility' // read and change who may see it (owner rule, US-98)
  | 'dashboard.view' // list, view, data with filter values, filter candidates
  | 'dashboard.create'
  | 'dashboard.edit' // incl. layout and filter config (owner rule)
  | 'dashboard.delete' // (owner rule)
  | 'dashboard.visibility' // read and change who may see it (owner rule, US-98)
  | 'report.view' // list, detail, render (visibility enforced by backend, US-97)
  | 'report.create' // create, preview and its generated SQL (US-94, US-96)
  | 'report.edit' // read template, update (owner rule, US-96)
  | 'report.viewSql' // generated SQL of a saved report (owner rule, US-94)
  | 'report.viewSqlOfSqlDataset' // when any source is a SQL dataset, saved or not (US-94)
  | 'report.delete' // (owner rule, US-96)
  | 'report.visibility' // read and change who may see it, publishing included (owner rule, US-97, US-98)
  | 'audit.view' // audit log list (US-93)

interface Rule {
  roles: readonly Role[]
  /** "任何人的 / 只限自己的": ADMIN may act on anyone's resource, EDITOR only on its own. */
  ownerOnlyForEditor?: true
}

const ALL: readonly Role[] = ['ADMIN', 'EDITOR', 'VIEWER']
const WRITERS: readonly Role[] = ['ADMIN', 'EDITOR']
const ADMIN_ONLY: readonly Role[] = ['ADMIN']

const RULES: Record<Action, Rule> = {
  'user.manage': { roles: ADMIN_ONLY },
  'datasource.view': { roles: WRITERS },
  'datasource.manage': { roles: ADMIN_ONLY },
  'dataset.view': { roles: WRITERS },
  'dataset.create': { roles: WRITERS },
  'dataset.sql': { roles: ADMIN_ONLY },
  'dataset.edit': { roles: WRITERS, ownerOnlyForEditor: true },
  'dataset.delete': { roles: WRITERS, ownerOnlyForEditor: true },
  'chart.view': { roles: ALL },
  'chart.create': { roles: WRITERS },
  'chart.preview': { roles: WRITERS },
  'chart.viewSql': { roles: WRITERS },
  'chart.viewSqlOfSqlDataset': { roles: ADMIN_ONLY },
  'chart.edit': { roles: WRITERS, ownerOnlyForEditor: true },
  'chart.delete': { roles: WRITERS, ownerOnlyForEditor: true },
  'chart.visibility': { roles: WRITERS, ownerOnlyForEditor: true },
  'dashboard.view': { roles: ALL },
  'dashboard.create': { roles: WRITERS },
  'dashboard.edit': { roles: WRITERS, ownerOnlyForEditor: true },
  'dashboard.delete': { roles: WRITERS, ownerOnlyForEditor: true },
  'dashboard.visibility': { roles: WRITERS, ownerOnlyForEditor: true },
  'report.view': { roles: ALL },
  'report.create': { roles: WRITERS },
  'report.edit': { roles: WRITERS, ownerOnlyForEditor: true },
  'report.viewSql': { roles: WRITERS, ownerOnlyForEditor: true },
  'report.viewSqlOfSqlDataset': { roles: ADMIN_ONLY },
  'report.delete': { roles: WRITERS, ownerOnlyForEditor: true },
  'report.visibility': { roles: WRITERS, ownerOnlyForEditor: true },
  'audit.view': { roles: ADMIN_ONLY },
}

/** Anything with an owner: Dataset, Chart, Dashboard, Report and their summaries. */
export interface OwnedResource {
  ownerId: Id
}

export const useAuthStore = defineStore('auth', () => {
  const user = ref<CurrentUser | null>(null)
  /** True once we know whether there is a session (GET /me answered, login, logout or 401). */
  const loaded = ref(false)
  let loading: Promise<void> | null = null

  const role = computed<Role | null>(() => user.value?.role ?? null)
  const isLoggedIn = computed(() => user.value !== null)
  /** Decides what "today" is in relative dates of reports (架构 §2.8.6). An older backend does not send it. */
  const serverTimeZone = computed<string>(() => user.value?.serverTimeZone ?? FALLBACK_TIME_ZONE)

  /**
   * Restores the session after a page load via GET /api/auth/me (US-03). Called by the
   * router guard before navigation. Concurrent calls share a request. Cache a user or
   * a confirmed 401, but surface temporary failures and retry on the next navigation.
   */
  function ensureLoaded(): Promise<void> {
    if (loaded.value) return Promise.resolve()
    if (!loading) {
      loading = authApi
        .getCurrentUser()
        .then((me) => {
          user.value = me
          loaded.value = true
        })
        .catch((e: unknown) => {
          if (!isApiError(e) || e.status !== 401) throw e
          clear()
        })
        .finally(() => {
          loading = null
        })
    }
    return loading
  }

  async function login(username: string, password: string): Promise<CurrentUser> {
    const me = await authApi.login({ username, password })
    user.value = me
    loaded.value = true
    // The backend rotated the CSRF token (ADR-004 §9). A failure here resurfaces on the next write.
    await fetchCsrfToken().catch(() => undefined)
    return me
  }

  /**
   * Ends the session. A 401 means it had already ended, which counts as success.
   * Other errors are rethrown and the user stays logged in (the session may still be valid).
   */
  async function logout(): Promise<void> {
    try {
      await authApi.logout()
    } catch (e) {
      if (!isApiError(e) || e.code !== 'UNAUTHENTICATED') throw e
    }
    clear()
    await fetchCsrfToken().catch(() => undefined)
  }

  /** Forget the user without calling the backend (401 seen elsewhere, 架构 §3.3 step 6). */
  function clear(): void {
    user.value = null
    loaded.value = true
  }

  /**
   * PRD §1. For owner-checked actions pass the resource: EDITOR gets `true` only when it
   * owns it, and `false` when no resource is given. The backend checks again (US-06).
   */
  function can(action: Action, resource?: OwnedResource): boolean {
    const me = user.value
    if (!me) return false
    const rule = RULES[action]
    if (!rule.roles.includes(me.role)) return false
    if (rule.ownerOnlyForEditor && me.role === 'EDITOR') {
      return resource !== undefined && resource.ownerId === me.id
    }
    return true
  }

  return { user, loaded, role, isLoggedIn, serverTimeZone, ensureLoaded, login, logout, clear, can }
})
