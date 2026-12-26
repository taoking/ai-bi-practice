// Fixed data for unit tests (架构 §3.1 "mock").
// Every fixture is bound to a generated type with `satisfies`, so a contract change
// that makes it stale fails `npm run typecheck`.
import type { CurrentUser, Role, UserPage } from '../../api/types'
import { markFixture } from './marker'

/** Found by `npm run check:dist` if any of this data reaches a production build (marker.ts). */
export const FIXTURE_MARKER = '__BI_FIXTURE__:users'

export const currentUsers = markFixture({
  ADMIN: { id: 1, username: 'admin', displayName: '管理员', role: 'ADMIN', serverTimeZone: 'Asia/Shanghai' },
  EDITOR: { id: 2, username: 'editor', displayName: '编辑者', role: 'EDITOR', serverTimeZone: 'Asia/Shanghai' },
  VIEWER: { id: 3, username: 'viewer', displayName: '查看者', role: 'VIEWER', serverTimeZone: 'Asia/Shanghai' },
} satisfies Record<Role, CurrentUser>, FIXTURE_MARKER)

export const userPage = markFixture({
  items: [
    {
      id: 1,
      username: 'admin',
      displayName: '管理员',
      role: 'ADMIN',
      enabled: true,
      version: 0,
      createdAt: '2026-11-30T08:00:00Z',
      updatedAt: '2026-11-30T08:00:00Z',
    },
    {
      id: 2,
      username: 'editor',
      displayName: '编辑者',
      role: 'EDITOR',
      enabled: true,
      version: 3,
      createdAt: '2026-11-30T08:05:00Z',
      updatedAt: '2026-11-30T09:12:30.123Z',
    },
    {
      id: 3,
      username: 'viewer',
      displayName: '查看者',
      role: 'VIEWER',
      enabled: false,
      version: 1,
      createdAt: '2026-11-30T08:06:00Z',
      updatedAt: '2026-11-30T08:30:00Z',
    },
  ],
  page: 1,
  size: 20,
  total: 3,
} satisfies UserPage, FIXTURE_MARKER)
