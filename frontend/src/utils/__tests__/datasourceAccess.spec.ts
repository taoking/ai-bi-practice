// The texts are fixed (CR-007 §3.1, PRD US-95): a changed word here is a change of what users were told.
import { describe, expect, it } from 'vitest'
import { ApiError } from '../../api/errors'
import {
  ACCESS_SCOPE_NOTICE,
  CHART_PUBLISH_NOTICE,
  DASHBOARD_PUBLISH_NOTICE,
  isNotGranted,
  NOT_GRANTED_NOTICE,
} from '../datasourceAccess'

describe('datasource usage grants (US-95)', () => {
  it('uses the fixed texts word for word', () => {
    expect(CHART_PUBLISH_NOTICE).toBe('保存后，可见范围内的用户都能看到这张图的数据，即使他们没有该数据源的使用授权。')
    expect(DASHBOARD_PUBLISH_NOTICE).toBe(
      '保存后，可见范围内的用户都能看到筛选器字段的全部取值（前提是仪表盘上有其可查看的相关图表），并能按筛选器和联动字段任意切分可查看图表的数据。这些取值不受图表自身条件限制；可见范围内的用户包括没有该数据源使用授权的人。',
    )
    expect(ACCESS_SCOPE_NOTICE).toBe(
      '这里只管谁能用这个数据源做图。已经做好的图表、报表、仪表盘筛选器和联动，各自可见范围内的用户仍能看、能用。',
    )
    expect(NOT_GRANTED_NOTICE).toBe('你没有这个数据源的使用授权，请联系管理员。')
  })

  it('tells a missing grant from other 403s', () => {
    expect(isNotGranted(new ApiError(403, { code: 'DATASOURCE_NOT_GRANTED', message: '' }))).toBe(true)
    expect(isNotGranted(new ApiError(403, { code: 'FORBIDDEN', message: '' }))).toBe(false)
    expect(isNotGranted(new Error('DATASOURCE_NOT_GRANTED'))).toBe(false)
  })
})
