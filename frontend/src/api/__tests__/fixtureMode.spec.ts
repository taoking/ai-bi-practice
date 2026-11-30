import { afterEach, describe, expect, it, vi } from 'vitest'

async function loadFlag(): Promise<boolean> {
  vi.resetModules()
  const mod = await import('../fixtureMode')
  return mod.USE_FIXTURES
}

describe('USE_FIXTURES', () => {
  afterEach(() => {
    vi.unstubAllEnvs()
  })

  it('is on in dev when VITE_USE_FIXTURES=true', async () => {
    vi.stubEnv('DEV', true)
    vi.stubEnv('VITE_USE_FIXTURES', 'true')
    expect(await loadFlag()).toBe(true)
  })

  it('is off in dev by default', async () => {
    vi.stubEnv('DEV', true)
    vi.stubEnv('VITE_USE_FIXTURES', undefined)
    expect(await loadFlag()).toBe(false)
  })

  it('ignores values other than "true"', async () => {
    vi.stubEnv('DEV', true)
    vi.stubEnv('VITE_USE_FIXTURES', '1')
    expect(await loadFlag()).toBe(false)
  })

  it('is always off outside dev (production build)', async () => {
    vi.stubEnv('DEV', false)
    vi.stubEnv('PROD', true)
    vi.stubEnv('VITE_USE_FIXTURES', 'true')
    expect(await loadFlag()).toBe(false)
  })
})
