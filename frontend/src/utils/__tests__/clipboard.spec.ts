import { afterEach, describe, expect, it, vi } from 'vitest'
import { copyText } from '../clipboard'

afterEach(() => {
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})

describe('copyText', () => {
  it('uses the async clipboard API when available', async () => {
    const writeText = vi.fn(() => Promise.resolve())
    vi.stubGlobal('navigator', { ...navigator, clipboard: { writeText } })
    await expect(copyText('id-1')).resolves.toBe(true)
    expect(writeText).toHaveBeenCalledWith('id-1')
  })

  it('falls back to execCommand outside secure contexts', async () => {
    vi.stubGlobal('navigator', { ...navigator, clipboard: undefined })
    const exec = vi.fn(() => true)
    Object.defineProperty(document, 'execCommand', { value: exec, configurable: true })

    await expect(copyText('id-2')).resolves.toBe(true)
    expect(exec).toHaveBeenCalledWith('copy')
    expect(document.querySelector('textarea')).toBeNull()

    Reflect.deleteProperty(document, 'execCommand')
  })

  it('returns false when nothing works', async () => {
    vi.stubGlobal('navigator', {
      ...navigator,
      clipboard: { writeText: () => Promise.reject(new Error('denied')) },
    })
    Object.defineProperty(document, 'execCommand', {
      value: () => {
        throw new Error('unsupported')
      },
      configurable: true,
    })

    await expect(copyText('id-3')).resolves.toBe(false)

    Reflect.deleteProperty(document, 'execCommand')
  })
})
