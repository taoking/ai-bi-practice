// Type conformance of fixtures is checked by `satisfies` at typecheck time.
// These tests cover the invariants the type system cannot express.
import { describe, expect, it } from 'vitest'
import { barRegionAmount, emptyResult } from '../queryResults'
import { currentUsers, userPage } from '../users'

describe('query result fixtures', () => {
  it.each([
    ['barRegionAmount', barRegionAmount],
    ['emptyResult', emptyResult],
  ])('%s: rowCount and row width match columns', (_name, result) => {
    expect(result.rowCount).toBe(result.rows.length)
    expect(result.rows.length).toBeLessThanOrEqual(result.limit)
    for (const row of result.rows) {
      expect(row).toHaveLength(result.columns.length)
    }
  })

  it('column keys are unique', () => {
    const keys = barRegionAmount.columns.map((c) => c.key)
    expect(new Set(keys).size).toBe(keys.length)
  })
})

describe('user fixtures', () => {
  it('one current user per role, keyed by its role', () => {
    for (const [role, user] of Object.entries(currentUsers)) {
      expect(user.role).toBe(role)
    }
  })

  it('page total matches items', () => {
    expect(userPage.total).toBe(userPage.items.length)
  })
})
