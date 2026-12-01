// /api/users/* (openapi.yaml tag `users`, PRD US-05). One function per operation. ADMIN only.
import { request } from '../http'
import { ApiError } from '../errors'
import { USE_FIXTURES } from '../fixtureMode'
import type { Id, PathParams, QueryParams, RequestBody, SuccessResponse, User } from '../types'
import { userPage } from '../../test/fixtures/users'
import { fixtureSessionUsername } from './auth'

type UserId = PathParams<'getUser'>['id']

/** GET /api/users (operationId `listUsers`). `q` matches username and display name. */
export function listUsers(
  query: QueryParams<'listUsers'> = {},
  signal?: AbortSignal,
): Promise<SuccessResponse<'listUsers'>> {
  if (USE_FIXTURES) return fixtures.list(query)
  return request<SuccessResponse<'listUsers'>>('GET', '/users', { query, signal })
}

/** POST /api/users (operationId `createUser`). */
export function createUser(body: RequestBody<'createUser'>): Promise<SuccessResponse<'createUser'>> {
  if (USE_FIXTURES) return fixtures.create(body)
  return request<SuccessResponse<'createUser'>>('POST', '/users', { body })
}

/** GET /api/users/{id} (operationId `getUser`). */
export function getUser(id: UserId, signal?: AbortSignal): Promise<SuccessResponse<'getUser'>> {
  if (USE_FIXTURES) return fixtures.get(id)
  return request<SuccessResponse<'getUser'>>('GET', `/users/${id}`, { signal })
}

/** PUT /api/users/{id} (operationId `updateUser`); `version` must be the one read. */
export function updateUser(
  id: UserId,
  body: RequestBody<'updateUser'>,
): Promise<SuccessResponse<'updateUser'>> {
  if (USE_FIXTURES) return fixtures.update(id, body)
  return request<SuccessResponse<'updateUser'>>('PUT', `/users/${id}`, { body })
}

/** DELETE /api/users/{id} (operationId `deleteUser`); resolves with undefined (204). */
export function deleteUser(id: UserId): Promise<SuccessResponse<'deleteUser'>> {
  if (USE_FIXTURES) return fixtures.remove(id)
  return request<SuccessResponse<'deleteUser'>>('DELETE', `/users/${id}`)
}

/** POST /api/users/{id}/reset-password (operationId `resetUserPassword`). */
export function resetUserPassword(
  id: UserId,
  body: RequestBody<'resetUserPassword'>,
): Promise<SuccessResponse<'resetUserPassword'>> {
  if (USE_FIXTURES) return fixtures.resetPassword(id)
  return request<SuccessResponse<'resetUserPassword'>>('POST', `/users/${id}/reset-password`, { body })
}

/** POST /api/users/{id}/enable (operationId `enableUser`). */
export function enableUser(id: UserId): Promise<SuccessResponse<'enableUser'>> {
  if (USE_FIXTURES) return fixtures.setEnabled(id, true)
  return request<SuccessResponse<'enableUser'>>('POST', `/users/${id}/enable`)
}

/** POST /api/users/{id}/disable (operationId `disableUser`). */
export function disableUser(id: UserId): Promise<SuccessResponse<'disableUser'>> {
  if (USE_FIXTURES) return fixtures.setEnabled(id, false)
  return request<SuccessResponse<'disableUser'>>('POST', `/users/${id}/disable`)
}

// ---- `npm run dev:fixtures` only (架构 §3.1). Remove once the backend (#31) is in use. ----
// An in-memory copy of src/test/fixtures/users.ts, lost on page reload. It mimics the rules a
// page reacts to: VERSION_CONFLICT, DUPLICATE_NAME, SELF_OPERATION, LAST_ADMIN and, for
// `editor`, RESOURCE_IN_USE. Field formats are not re-checked here.

// Built on first use, not at module load: a top-level `userPage.items.map(...)` is a call the
// bundler must keep, which pulled the fixture users into the production bundle (PR #61 review).
let db: { users: User[]; nextId: number } | null = null

function data(): { users: User[]; nextId: number } {
  if (!db) {
    const users = userPage.items.map((u) => ({ ...u }))
    db = { users, nextId: Math.max(...users.map((u) => u.id)) + 1 }
  }
  return db
}

/** Users that own resources in the fixture world, so deleting them gives RESOURCE_IN_USE. */
const OWNERS_WITH_RESOURCES = new Set(['editor'])

function now(): string {
  return new Date().toISOString()
}

function find(id: Id): User {
  const user = data().users.find((u) => u.id === id)
  if (!user) {
    throw new ApiError(404, {
      code: 'NOT_FOUND',
      message: '用户不存在',
      details: { resourceType: 'USER' },
    })
  }
  return user
}

function selfOperation(field: string): ApiError {
  return new ApiError(400, {
    code: 'VALIDATION_FAILED',
    message: '请求参数不合法',
    fieldErrors: [{ field, code: 'SELF_OPERATION', message: '不能对自己执行此操作' }],
  })
}

function lastAdmin(): ApiError {
  return new ApiError(409, { code: 'LAST_ADMIN', message: '系统里至少要保留一个启用的管理员' })
}

function enabledAdminsExcept(id: Id): number {
  return data().users.filter((u) => u.id !== id && u.role === 'ADMIN' && u.enabled).length
}

function isSelf(user: User): boolean {
  return user.username === fixtureSessionUsername()
}

function touch(user: User, change: Partial<User>): User {
  Object.assign(user, change, { version: user.version + 1, updatedAt: now() })
  return { ...user }
}

export const fixtures = {
  /** Back to the initial fixture data (tests). */
  reset(): void {
    db = null
  },

  async list(query: QueryParams<'listUsers'>): Promise<SuccessResponse<'listUsers'>> {
    const page = query.page ?? 1
    const size = query.size ?? 20
    const [field, dir] = (query.sort ?? 'updatedAt,desc').split(',') as [keyof User, string]
    const q = (query.q ?? '').trim().toLowerCase()
    const matched = data()
      .users.filter((u) => q === '' || u.username.toLowerCase().includes(q) || u.displayName.toLowerCase().includes(q))
      .sort((a, b) => {
        const av = String(a[field])
        const bv = String(b[field])
        const c = av < bv ? -1 : av > bv ? 1 : 0
        return (dir === 'desc' ? -c : c) || a.id - b.id
      })
    return {
      items: matched.slice((page - 1) * size, page * size).map((u) => ({ ...u })),
      page,
      size,
      total: matched.length,
    }
  },

  async get(id: Id): Promise<User> {
    return { ...find(id) }
  },

  async create(body: RequestBody<'createUser'>): Promise<User> {
    const db = data()
    if (db.users.some((u) => u.username.toLowerCase() === body.username.toLowerCase())) {
      throw new ApiError(409, {
        code: 'DUPLICATE_NAME',
        message: '用户名已存在',
        details: { field: 'username' },
      })
    }
    const at = now()
    const user: User = {
      id: db.nextId++,
      username: body.username,
      displayName: body.displayName.trim(),
      role: body.role,
      enabled: true,
      version: 0,
      createdAt: at,
      updatedAt: at,
    }
    db.users.push(user)
    return { ...user }
  },

  async update(id: Id, body: RequestBody<'updateUser'>): Promise<User> {
    const user = find(id)
    if (body.version !== user.version) {
      throw new ApiError(409, {
        code: 'VERSION_CONFLICT',
        message: '该内容已被其他人修改',
        details: { currentVersion: user.version },
      })
    }
    if (isSelf(user) && body.role !== 'ADMIN') throw selfOperation('role')
    if (user.role === 'ADMIN' && user.enabled && body.role !== 'ADMIN' && enabledAdminsExcept(id) === 0) {
      throw lastAdmin()
    }
    return touch(user, { displayName: body.displayName.trim(), role: body.role })
  },

  async remove(id: Id): Promise<undefined> {
    const user = find(id)
    if (isSelf(user)) throw selfOperation('id')
    if (OWNERS_WITH_RESOURCES.has(user.username)) {
      throw new ApiError(409, {
        code: 'RESOURCE_IN_USE',
        message: '该用户名下还有资源，不能删除',
        details: {
          total: 2,
          references: [
            { type: 'DATASET', id: 11, name: '订单明细', ownerId: user.id, ownerName: user.displayName },
            { type: 'CHART', id: 21, name: '各区域销售额', ownerId: user.id, ownerName: user.displayName },
          ],
        },
      })
    }
    if (user.role === 'ADMIN' && user.enabled && enabledAdminsExcept(id) === 0) throw lastAdmin()
    const db = data()
    db.users = db.users.filter((u) => u.id !== id)
    return undefined
  },

  async resetPassword(id: Id): Promise<User> {
    return touch(find(id), {})
  },

  async setEnabled(id: Id, enabled: boolean): Promise<User> {
    const user = find(id)
    if (!enabled) {
      if (isSelf(user)) throw selfOperation('id')
      if (user.role === 'ADMIN' && user.enabled && enabledAdminsExcept(id) === 0) throw lastAdmin()
    }
    return touch(user, { enabled })
  },
}
