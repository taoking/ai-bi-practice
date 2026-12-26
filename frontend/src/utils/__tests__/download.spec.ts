import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { filenameFromContentDisposition, saveBlob, toSafeFilename } from '../download'

describe('filenameFromContentDisposition', () => {
  it.each<[string | null, string | undefined]>([
    [`attachment; filename="_ 2026.xlsx"; filename*=UTF-8''%E6%9C%88%E6%8A%A5%202026.xlsx`, '月报 2026.xlsx'],
    [`attachment; filename*=utf-8'zh'%E6%9C%88.xlsx; filename="b.xlsx"`, '月.xlsx'],
    ['attachment; filename="a; filename*=UTF-8\'\'x.xlsx"', "a; filename*=UTF-8''x.xlsx"],
    ['attachment; filename="a\\"b.xlsx"', 'a"b.xlsx'],
    ['attachment; FileName=plain.xlsx', 'plain.xlsx'],
    // Unreadable `filename*`: the plain one.
    [`attachment; filename="b.xlsx"; filename*=UTF-8''%E6%9C`, 'b.xlsx'],
    [`attachment; filename="b.xlsx"; filename*=GBK''%D4%C2`, 'b.xlsx'],
    [`attachment; filename*=UTF-8''%ZZ`, undefined],
    ['attachment', undefined],
    ['', undefined],
    [null, undefined],
  ])('%s', (header, expected) => {
    expect(filenameFromContentDisposition(header)).toBe(expected)
  })
})

describe('toSafeFilename', () => {
  it.each([
    ['月报 2026.xlsx', '月报 2026.xlsx'],
    ['月报 v1.2', '月报 v1.2.xlsx'],
    ['A.XLSX', 'A.xlsx'],
    ['a/b\\c:d*e?"f<g>h|i', 'a b c d e  f g h i.xlsx'],
    ['../../etc/passwd', 'etc passwd.xlsx'],
    ['x\u202Exslx.exe\r\n\0', 'x xslx.exe.xlsx'],
    [' ... ', '报表.xlsx'],
    ['', '报表.xlsx'],
    ['家👨‍👩‍👧', '家👨‍👩‍👧.xlsx'],
  ])('%j', (name, expected) => {
    expect(toSafeFilename(name, '.xlsx', '报表')).toBe(expected)
  })

  it('limits the length without splitting a character', () => {
    expect(toSafeFilename('😀'.repeat(300), '.xlsx', '报表')).toBe('😀'.repeat(120) + '.xlsx')
  })
})

describe('saveBlob', () => {
  const createObjectURL = vi.fn(() => 'blob:x')
  const revokeObjectURL = vi.fn()

  beforeEach(() => {
    vi.useFakeTimers()
    vi.clearAllMocks()
    Object.assign(URL, { createObjectURL, revokeObjectURL })
  })
  afterEach(() => {
    vi.useRealTimers()
    vi.restoreAllMocks()
    Reflect.deleteProperty(URL, 'createObjectURL')
    Reflect.deleteProperty(URL, 'revokeObjectURL')
  })

  it('clicks a download link once, removes it, and frees the URL later, also when the click fails', () => {
    const clicked: Array<[string, string]> = []
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
      clicked.push([this.href, this.download])
    })
    const blob = new Blob(['x'])
    saveBlob(blob, '月报.xlsx')
    expect(createObjectURL).toHaveBeenCalledWith(blob)
    expect(clicked).toEqual([['blob:x', '月报.xlsx']])
    expect(document.querySelector('a[download]')).toBeNull()
    expect(revokeObjectURL).not.toHaveBeenCalled()
    vi.runAllTimers()
    expect(revokeObjectURL).toHaveBeenCalledExactlyOnceWith('blob:x')

    click.mockImplementation(() => {
      throw new Error('blocked')
    })
    expect(() => saveBlob(blob, 'x')).toThrow('blocked')
    vi.runAllTimers()
    expect(revokeObjectURL).toHaveBeenCalledTimes(2)
  })
})
