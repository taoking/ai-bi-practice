import { describe, expect, it } from 'vitest'
import { reportVisibilityLabel, reportVisibilityTagType } from '../visibility'

describe('report visibility helpers (openapi.yaml `ReportVisibility`)', () => {
  it('labels all known visibility states', () => {
    expect(reportVisibilityLabel('UNPUBLISHED')).toBe('未发布')
    expect(reportVisibilityLabel('ALL_USERS')).toBe('已发布')
    expect(reportVisibilityLabel('SPECIFIC_USERS')).toBe('指定用户可见')
    expect(reportVisibilityTagType('UNPUBLISHED')).toBe('warning')
    expect(reportVisibilityTagType('ALL_USERS')).toBe('success')
  })

  it('displays unknown future visibility values as-is instead of assuming published', () => {
    expect(reportVisibilityLabel('SPECIFIED_USERS')).toBe('SPECIFIED_USERS')
    expect(reportVisibilityTagType('SPECIFIED_USERS')).toBe('info')
  })
})
