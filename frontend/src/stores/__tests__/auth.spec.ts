import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { ApiError, backendUnavailable } from '../../api/errors'
import type { CurrentUser, Role } from '../../api/types'
import { currentUsers } from '../../test/fixtures/users'
import { useAuthStore, type Action } from '../auth'

const api = vi.hoisted(() => ({
  login: vi.fn(),
  logout: vi.fn(),
  getCurrentUser: vi.fn(),
}))
const http = vi.hoisted(() => ({ fetchCsrfToken: vi.fn() }))

vi.mock('../../api/endpoints/auth', () => api)
vi.mock('../../api/http', () => http)

const unauthenticated = () => new ApiError(401, { code: 'UNAUTHENTICATED', message: '未登录' })

beforeEach(() => {
  setActivePinia(createPinia())
  for (const fn of [...Object.values(api), http.fetchCsrfToken]) fn.mockReset()
  http.fetchCsrfToken.mockResolvedValue(undefined)
})

function loginAs(role: Role) {
  const auth = useAuthStore()
  auth.user = { ...currentUsers[role] }
  auth.loaded = true
  return auth
}

describe('can(): PRD §1 matrix', () => {
  // Written out from the PRD table, not derived from the store's rules. A Record, so a new
  // Action without a row here fails typecheck.
  // Columns: ADMIN, EDITOR on own resource, EDITOR on someone else's, VIEWER.
  const Y = true
  const N = false
  const matrix: Record<Action, [boolean, boolean, boolean, boolean]> = {
    // 用户管理
    'user.manage': [Y, N, N, N],
    // 数据源：列表、详情、表结构树、表预览 / 新建、修改、删除、连接测试、同步
    'datasource.view': [Y, Y, Y, N],
    'datasource.manage': [Y, N, N, N],
    // 单表数据集新建；SQL 数据集新建、改 SQL、试运行
    'dataset.create': [Y, Y, Y, N],
    'dataset.sql': [Y, N, N, N],
    // 数据集改名、改字段元数据、删除：ADMIN 任何人的，EDITOR 只限自己的
    'dataset.edit': [Y, Y, N, N],
    'dataset.delete': [Y, Y, N, N],
    'dataset.view': [Y, Y, Y, N],
    // 图表
    'chart.create': [Y, Y, Y, N],
    'chart.edit': [Y, Y, N, N],
    'chart.visibility': [Y, Y, N, N],
    'chart.delete': [Y, Y, N, N],
    'chart.preview': [Y, Y, Y, N],
    // 查看图表生成的 SQL：EDITOR 不论图表是谁的，但只限单表数据集
    'chart.viewSql': [Y, Y, Y, N],
    'chart.viewSqlOfSqlDataset': [Y, N, N, N],
    'chart.view': [Y, Y, Y, Y],
    // 仪表盘
    'dashboard.create': [Y, Y, Y, N],
    'dashboard.edit': [Y, Y, N, N],
    'dashboard.delete': [Y, Y, N, N],
    'dashboard.view': [Y, Y, Y, Y],
    // 报表
    'report.create': [Y, Y, Y, N],
    'report.edit': [Y, Y, N, N],
    'report.viewSql': [Y, Y, N, N],
    'report.viewSqlOfSqlDataset': [Y, N, N, N],
    'report.delete': [Y, Y, N, N],
    'dashboard.visibility': [Y, Y, N, N],
    'report.visibility': [Y, Y, N, N],
    'report.view': [Y, Y, Y, Y],
    // 审计日志：查看
    'audit.view': [Y, N, N, N],
  }
  const rows = Object.entries(matrix).map(([a, r]) => [a as Action, ...r] as const)

  const editorId = currentUsers.EDITOR.id
  const own = { ownerId: editorId }
  const others = { ownerId: editorId + 100 }

  it.each(rows)('%s', (action, admin, editorOwn, editorOther, viewer) => {
    expect(loginAs('ADMIN').can(action, others)).toBe(admin)
    expect(loginAs('EDITOR').can(action, own)).toBe(editorOwn)
    expect(loginAs('EDITOR').can(action, others)).toBe(editorOther)
    expect(loginAs('VIEWER').can(action, own)).toBe(viewer)
  })

  it('owner actions without a resource: ADMIN yes, EDITOR no', () => {
    expect(loginAs('ADMIN').can('chart.edit')).toBe(true)
    expect(loginAs('EDITOR').can('chart.edit')).toBe(false)
    expect(loginAs('EDITOR').can('chart.create')).toBe(true)
  })

  it('nothing is allowed when logged out', () => {
    const auth = useAuthStore()
    expect(auth.can('chart.view')).toBe(false)
  })
})

describe('ensureLoaded (US-03: restore after refresh)', () => {
  it('restores the user from GET /me', async () => {
    api.getCurrentUser.mockResolvedValue(currentUsers.EDITOR)
    const auth = useAuthStore()

    await auth.ensureLoaded()

    expect(auth.user).toEqual(currentUsers.EDITOR)
    expect(auth.role).toBe('EDITOR')
    expect(auth.loaded).toBe(true)
  })

  it('calls /me once, sharing concurrent calls', async () => {
    api.getCurrentUser.mockResolvedValue(currentUsers.ADMIN)
    const auth = useAuthStore()

    await Promise.all([auth.ensureLoaded(), auth.ensureLoaded()])
    await auth.ensureLoaded()

    expect(api.getCurrentUser).toHaveBeenCalledOnce()
  })

  it('treats 401 as logged out without throwing', async () => {
    api.getCurrentUser.mockRejectedValue(unauthenticated())
    const auth = useAuthStore()

    await expect(auth.ensureLoaded()).resolves.toBeUndefined()
    expect(auth.isLoggedIn).toBe(false)
    expect(auth.loaded).toBe(true)
  })

  it('shares the failed request and retries once for concurrent callers', async () => {
    const error = backendUnavailable()
    api.getCurrentUser.mockRejectedValueOnce(error).mockResolvedValue(currentUsers.EDITOR)
    const auth = useAuthStore()

    const results = await Promise.allSettled([auth.ensureLoaded(), auth.ensureLoaded()])
    expect(results).toEqual(Array(2).fill({ status: 'rejected', reason: error }))
    expect(auth.loaded).toBe(false)
    expect(api.getCurrentUser).toHaveBeenCalledOnce()

    await Promise.all([auth.ensureLoaded(), auth.ensureLoaded()])
    expect(auth.user).toEqual(currentUsers.EDITOR)
    expect(auth.loaded).toBe(true)
    expect(api.getCurrentUser).toHaveBeenCalledTimes(2)
  })
})

describe('serverTimeZone (架构 §2.8.6)', () => {
  it('comes with the user, and changes with the next login', async () => {
    api.getCurrentUser.mockResolvedValue(currentUsers.VIEWER)
    api.login.mockResolvedValue({ ...currentUsers.VIEWER, serverTimeZone: 'America/New_York' })
    const auth = useAuthStore()
    expect(auth.serverTimeZone).toBe('UTC')
    await auth.ensureLoaded()
    expect(auth.serverTimeZone).toBe('Asia/Shanghai')
    auth.clear()
    await auth.login('viewer', 'pw')
    expect(auth.serverTimeZone).toBe('America/New_York')
  })

  it('is UTC with a backend that does not send it yet', async () => {
    const older: Partial<CurrentUser> = { ...currentUsers.VIEWER }
    delete older.serverTimeZone
    api.getCurrentUser.mockResolvedValue(older)
    const auth = useAuthStore()
    await auth.ensureLoaded()
    expect(auth.serverTimeZone).toBe('UTC')
  })
})

describe('login / logout', () => {
  it('login stores the user and refreshes the CSRF token afterwards', async () => {
    api.login.mockResolvedValue(currentUsers.VIEWER)
    const auth = useAuthStore()

    await auth.login('viewer', 'pw')

    expect(api.login).toHaveBeenCalledWith({ username: 'viewer', password: 'pw' })
    expect(auth.user).toEqual(currentUsers.VIEWER)
    expect(http.fetchCsrfToken).toHaveBeenCalledOnce()
    expect(api.login.mock.invocationCallOrder[0]).toBeLessThan(
      http.fetchCsrfToken.mock.invocationCallOrder[0],
    )
  })

  it('failed login leaves the store untouched and rethrows', async () => {
    api.login.mockRejectedValue(new ApiError(401, { code: 'BAD_CREDENTIALS', message: 'x' }))
    const auth = useAuthStore()

    await expect(auth.login('a', 'b')).rejects.toMatchObject({ code: 'BAD_CREDENTIALS' })
    expect(auth.user).toBeNull()
    expect(http.fetchCsrfToken).not.toHaveBeenCalled()
  })

  it('logout clears the user and refreshes the CSRF token', async () => {
    api.logout.mockResolvedValue(undefined)
    const auth = loginAs('ADMIN')

    await auth.logout()

    expect(auth.user).toBeNull()
    expect(http.fetchCsrfToken).toHaveBeenCalledOnce()
  })

  it('logout on an already expired session (401) still logs out locally', async () => {
    api.logout.mockRejectedValue(unauthenticated())
    const auth = loginAs('ADMIN')

    await expect(auth.logout()).resolves.toBeUndefined()
    expect(auth.user).toBeNull()
  })

  it('logout keeps the user when the backend could not be reached', async () => {
    api.logout.mockRejectedValue(backendUnavailable())
    const auth = loginAs('ADMIN')

    await expect(auth.logout()).rejects.toMatchObject({ code: 'BACKEND_UNAVAILABLE' })
    expect(auth.user).toEqual(currentUsers.ADMIN)
  })

  it('clear forgets the user without a request', () => {
    const auth = loginAs('EDITOR')
    auth.clear()
    expect(auth.user).toBeNull()
    expect(auth.loaded).toBe(true)
    expect(api.logout).not.toHaveBeenCalled()
  })
})
