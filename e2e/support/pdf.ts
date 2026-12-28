import { expect, type Page } from '@playwright/test'
import { readFile } from 'node:fs/promises'
import { getDocument } from 'pdfjs-dist/legacy/build/pdf.mjs'

/** Exercise Chromium's actual beforeprint / afterprint and parse the produced bytes. */
export async function printPages(page: Page) {
  // Headless Linux workers may have no Chinese font. Serve a local fallback for the
  // duration of print, without changing the report's sizes, weights or line heights.
  const path = '/qa618-font.woff2'
  const font = new URL(
    '../node_modules/@fontsource-variable/noto-sans-sc/files/noto-sans-sc-chinese-simplified-wght-normal.woff2', import.meta.url,
  )
  const body = await readFile(font)
  await page.route('**' + path, (route) => route.fulfill({ body, contentType: 'font/woff2' }), { times: 1 })
  const style = await page.addStyleTag({ content: `
    @font-face { font-family: QAChinese; src: url(${path}); font-weight: 100 900; }
    @media print { body { font-family: QAChinese, sans-serif; } }
    @page { @bottom-center { font-family: QAChinese, sans-serif; } }
  ` })
  await page.evaluate(async () => { await document.fonts.load('13px QAChinese', '页') })
  const bytes = await page.pdf({ preferCSSPageSize: true })
  await style.evaluate((el) => el.parentNode!.removeChild(el))
  await expect(page.locator('[data-test="print-sheet"] table')).toHaveCount(0)
  const pdf = getDocument({ data: new Uint8Array(bytes), useSystemFonts: false })
  try {
    const doc = await pdf.promise
    const pages = []
    for (let i = 1; i <= doc.numPages; i++) {
      const sheet = await doc.getPage(i)
      const { width, height } = sheet.getViewport({ scale: 1 })
      const { items } = await sheet.getTextContent()
      // macOS fonts may map a Chinese character to its visually identical radical.
      const text = items.map((item) => 'str' in item ? item.str : '').join('')
        .replace(/[⼀-⿕]/g, (s) => s.normalize('NFKC')).replaceAll('⻚', '页').replace(/\s/g, '')
      const left = Math.min(...items.flatMap((item) => 'str' in item && item.str.trim() ? [item.transform[4]] : []))
      pages.push({ width, height, text, leftMm: left * 25.4 / 72 })
    }
    return pages
  } finally {
    await pdf.destroy()
  }
}
