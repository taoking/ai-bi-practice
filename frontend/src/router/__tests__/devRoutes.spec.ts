// The G3 sample page exists only under `npm run dev:fixtures` (#101). The build side is covered by
// `npm run check:dist`; here: tests, like builds, see the flag off and get no such route.
import { describe, expect, it } from 'vitest'
import { router } from '../index'

describe('dev-only routes', () => {
  it('VITE_USE_FIXTURES is the constant "false" outside dev:fixtures', () => {
    expect(import.meta.env.VITE_USE_FIXTURES).toBe('false')
  })

  it('no sample page route', () => {
    expect(router.hasRoute('dev-charts')).toBe(false)
    expect(router.resolve('/dev/charts').name).toBe('not-found')
  })
})
