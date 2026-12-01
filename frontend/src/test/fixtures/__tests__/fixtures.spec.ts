// Type conformance of fixtures is checked by `satisfies` at typecheck time.
// These tests cover the invariants the type system cannot express.
import { describe, expect, it } from 'vitest'
import { FIXTURE_MARKER_PREFIX, hasFixtureMarker, markFixture } from '../marker'
import { barRegionAmount, emptyResult } from '../queryResults'
import { currentUsers, userPage } from '../users'

// Every fixture module, so a new one cannot skip the marker (#68, `npm run check:dist`).
const modules = Object.entries(
  import.meta.glob<Record<string, unknown>>(['../*.ts', '!../marker.ts'], { eager: true }),
)

describe('fixture markers (npm run check:dist)', () => {
  it('finds the fixture modules', () => {
    expect(modules.map(([path]) => path)).toEqual(
      expect.arrayContaining(['../datasources.ts', '../queryResults.ts', '../users.ts']),
    )
  })

  it('each module exports its own FIXTURE_MARKER with the prefix check-dist looks for', () => {
    const markers = modules.map(([, m]) => m.FIXTURE_MARKER)
    for (const marker of markers) {
      expect(marker).toEqual(expect.stringMatching(new RegExp(`^${FIXTURE_MARKER_PREFIX}:\\w+$`)))
    }
    expect(new Set(markers).size).toBe(markers.length)
  })

  it.each(modules)('%s: every exported value carries the marker', (_path, m) => {
    const marker = m.FIXTURE_MARKER as string
    for (const [name, value] of Object.entries(m)) {
      if (name === 'FIXTURE_MARKER') continue
      expect(typeof value, name).toBe('object')
      expect(hasFixtureMarker(value as object, marker), name).toBe(true)
    }
  })

  it('the marker is invisible to equality, spreading and JSON', () => {
    const marked = markFixture({ a: 1 }, `${FIXTURE_MARKER_PREFIX}:test`)
    expect(marked).toStrictEqual({ a: 1 })
    expect({ ...marked }).not.toHaveProperty(`${FIXTURE_MARKER_PREFIX}:test`)
    expect(JSON.stringify(marked)).toBe('{"a":1}')
  })
})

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
