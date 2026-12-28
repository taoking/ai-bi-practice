import { describe, expect, it } from 'vitest'
import { ApiError } from '../../api/errors'
import type { ReportVisibilitySettings } from '../../api/types'
import { applyVisibility, isResourceNotVisible, visibilityLabel, visibilityTagType } from '../visibility'

describe('visibilityLabel (按人可见范围设计 §8.3)', () => {
  it.each([
    [{ visibility: 'UNPUBLISHED' }, '未发布', 'warning'],
    [{ visibility: 'ALL_USERS' }, '所有人', 'success'],
    [{ visibility: 'SPECIFIC_USERS', visibleUserCount: 3 }, '指定 3 人', 'info'],
    [{ visibility: 'SPECIFIC_USERS', visibleUserCount: 0 }, '仅自己', 'info'],
    // The number is only sent to the owner and ADMINs.
    [{ visibility: 'SPECIFIC_USERS' }, '指定可见', 'info'],
    [{ visibility: 'SOMETHING_NEW', visibleUserCount: 3 }, 'SOMETHING_NEW', 'info'],
  ])('%o is %s', (resource, label, type) => {
    expect(visibilityLabel(resource)).toBe(label)
    expect(visibilityTagType(resource.visibility)).toBe(type)
  })
})

describe('applyVisibility', () => {
  const user = {
    userId: 3, username: 'viewer', displayName: '查看者', role: 'VIEWER', enabled: true,
    grantedById: 2, grantedByName: 'editor', grantedAt: '2026-12-28T00:00:00Z',
  } as const
  const settings: ReportVisibilitySettings = { visibility: 'SPECIFIC_USERS', users: [user], version: 5 }
  const chart = { name: '销售额', visibility: 'ALL_USERS' as const, version: 4 }

  it('takes over mode, number of people and version', () => {
    expect(applyVisibility(chart, { settings, previousVersion: 4 })).toEqual({
      name: '销售额', visibility: 'SPECIFIC_USERS', visibleUserCount: 1, version: 5,
    })
  })

  it('has no number while the list is not in effect', () => {
    const all = applyVisibility({ ...chart, visibleUserCount: 1 }, { settings: { ...settings, visibility: 'ALL_USERS' }, previousVersion: 4 })
    expect(all.visibleUserCount).toBeUndefined()
  })

  it('keeps an older version, so that the next save conflicts instead of overwriting somebody else', () => {
    expect(applyVisibility({ ...chart, version: 3 }, { settings, previousVersion: 4 })).toMatchObject({
      visibility: 'SPECIFIC_USERS', version: 3,
    })
  })
})

it('isResourceNotVisible knows only RESOURCE_NOT_VISIBLE', () => {
  expect(isResourceNotVisible(new ApiError(403, { code: 'RESOURCE_NOT_VISIBLE', message: 'x' }))).toBe(true)
  expect(isResourceNotVisible(new ApiError(403, { code: 'FORBIDDEN', message: 'x' }))).toBe(false)
  expect(isResourceNotVisible(new Error('x'))).toBe(false)
})
