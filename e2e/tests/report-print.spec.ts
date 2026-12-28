import { expect, test } from '@playwright/test'
import { readFile } from 'node:fs/promises'
import { printPages } from '../support/pdf'
import { assertT1ReportTable, buildT1Template, createReportApi, readReportTable, T1_HEADERS } from '../support/report'
import { openReportView } from '../support/reportDesigner'
import { reportAuthor } from '../support/reportFormulas'
import { uiLogin } from '../support/ui'
import { readExport, readPrintLayout } from '../support/xlsx'

for (const lines of [true, false]) {
  test(`#618 US-97 T1 多页 PDF 和 Excel：${lines ? '底色和默认格线' : '标题下边框和重复表头'}`, async ({ page }) => {
    const f = await reportAuthor('e2e-print-')
    try {
      const t1 = buildT1Template((await f.source('pg')).orders)
      const margins = { top: 12, right: 8, bottom: 20, left: 11 }
      const template = {
        ...t1, columnWidths: [110, 122, 140, 135, 120].map((width, i) => ({ column: i + 1, width })),
        page: { paper: 'A4', orientation: 'PORTRAIT', margins, headerRows: { mode: 'ROWS', from: 2, to: 2 } },
        cells: t1.cells.map((cell) => {
          if (cell.row === 1) return { ...cell, columnSpan: 5, style: {
            fontSize: 24, bold: true, italic: true, color: '#C00000', backgroundColor: '#FFEE00',
            ...(!lines && { borders: { bottom: { style: 'THICK', color: '#0000FF' } } }),
          } }
          if (cell.row === 2) return { ...cell, style: { backgroundColor: '#AACCFF', bold: true } }
          return cell
        }),
      }
      const report = await createReportApi(f.api, template)
      await uiLogin(page, f.user.username, f.user.password)
      const body = await openReportView(page, report.id)
      const table = await readReportTable(body)
      const groups = assertT1ReportTable(table, '打印前')
      const title = body.locator('td[data-row="1"][data-col="1"]')
      await expect(title).toHaveCSS('font-size', '32px')
      await expect(title).toHaveCSS('font-weight', '700')
      await expect(title).toHaveCSS('font-style', 'italic')
      await expect(title).toHaveCSS('color', 'rgb(192, 0, 0)')
      await expect(title).toHaveCSS('background-color', 'rgb(255, 238, 0)')
      if (!lines) await expect(title).toHaveCSS('border-bottom', '3px solid rgb(0, 0, 255)')
      await page.evaluate(() => {
        window.addEventListener('beforeprint', () => {
          const sheet = document.querySelector('[data-test="print-sheet"]')!
          const title = getComputedStyle(sheet.querySelector('td')!)
          const header = getComputedStyle(sheet.querySelector('thead td')!)
          document.body.dataset.printCheck = JSON.stringify([
            title.fontSize, title.fontWeight, title.fontStyle, title.color, title.backgroundColor, header.backgroundColor, header.borderTop,
          ])
        }, { once: true })
      })
      const pages = await printPages(page)
      const printCss = await page.evaluate(() => JSON.parse(document.body.dataset.printCheck!))
      expect(printCss).toEqual([
        '32px', '700', 'italic', 'rgb(192, 0, 0)', 'rgb(255, 238, 0)', 'rgb(170, 204, 255)',
        lines ? '1px solid rgb(153, 153, 153)' : '3px solid rgb(0, 0, 255)',
      ])
      expect(Math.abs(pages[0].leftMm - margins.left)).toBeLessThan(1)
      expect(pages).toHaveLength(5)
      for (const [i, p] of pages.entries()) {
        expect(Math.round(p.width)).toBe(595)
        expect(Math.round(p.height)).toBe(842)
        expect(p.text).toContain(`第${i + 1}页/共5页`)
        expect(p.text).toContain(T1_HEADERS.join(''))
        expect(p.text).not.toMatch(/导出Excel|打印|刷新/)
      }
      const all = pages.map((p) => p.text).join('')
      expect(pages[0].text).toContain(report.name)
      expect(pages[0].text).toContain('取数时间')
      expect(pages.at(-1)!.text).toContain(table.matrix.at(-1)!.join(''))
      const orders = [...groups.values()].flat().map((r) => r.orderId + r.orderDate)
      expect(pages[0].text).toContain(orders[0])
      expect(pages.at(-1)!.text).toContain(orders.at(-1)!)
      for (const order of orders) expect(all.split(order), order).toHaveLength(2)
      const started = page.waitForEvent('download')
      await page.locator('[data-test="export"]').click()
      const download = await started
      const bytes = await readFile(await download.path())
      const out = readExport(bytes, [2, 2])
      const layout = readPrintLayout(bytes)
      expect(out.sheet.merges).toContain('A1:E1')
      expect(layout.setup).toMatchObject({ '@paperSize': '9', '@orientation': 'portrait', '@fitToWidth': '1', '@fitToHeight': '0' })
      expect(layout.fit['@fitToPage']).toBe('true')
      expect(layout.footer).toBe('&C第 &P 页 / 共 &N 页')
      expect(layout.options['@gridLines']).toBe(String(lines))
      for (const [side, mm] of Object.entries(margins)) expect(Number(layout.margins['@' + side]) * 25.4).toBeCloseTo(mm)
      expect(layout.style('A1')).toMatchObject({
        font: { sz: { '@val': '24.0' }, b: { '@val': 'true' }, i: { '@val': 'true' }, color: { '@rgb': 'FFC00000' } },
        fill: { fgColor: { '@rgb': 'FFFFEE00' }, '@patternType': 'solid' },
      })
      for (const col of 'ABCDE') {
        const header = layout.style(col + '2')
        expect(header.fill.fgColor['@rgb']).toBe('FFAACCFF')
        if (lines) {
          for (const side of ['left', 'right', 'top', 'bottom']) expect(header.border[side]['@style']).toBe('thin')
        } else {
          const border = { '@style': 'thick', color: { '@rgb': 'FF0000FF' } }
          expect(layout.style(col + '1').border.bottom).toEqual(border)
          expect(header.border.top).toEqual(border)
        }
      }
    } finally {
      await f.dispose()
    }
  })
}

test('#618 #609 多行合并大标题和 512 种字体组合写入 Excel', async () => {
  const f = await reportAuthor('e2e-fonts-')
  try {
    const sample = Array.from({ length: 512 }, (_, i) => ({
      id: 'c-' + i, row: Math.floor(i / 8) + 3, column: i % 8 + 1,
      content: { type: 'TEXT' as const, text: 'A' + i },
      style: {
        color: '#' + (0x110000 + 331 * i).toString(16), fontSize: 8 + (i % 12), bold: i % 2 === 1, italic: i % 4 > 1,
      },
    }))
    const report = await createReportApi(f.api, {
      templateVersion: 1, rowCount: 66, columnCount: 8, sources: [],
      cells: [
        { id: 'title', row: 1, column: 1, rowSpan: 2, columnSpan: 8,
          content: { type: 'TEXT', text: '销售统计 Sales 2026' }, style: { fontSize: 48, bold: true } },
        ...sample,
      ],
    })
    const res = await f.api.post(`/api/reports/${report.id}/export`, {})
    expect(res.status()).toBe(200)
    const bytes = await res.body()
    const layout = readPrintLayout(bytes)
    expect(readExport(bytes).sheet.merges).toContain('A1:H2')
    for (const { column, row, style } of sample) {
      const ref = 'ABCDEFGH'[column - 1] + row
      const { font } = layout.style(ref)
      expect([font.color['@rgb'], Number(font.sz['@val']), font.b?.['@val'] === 'true', font.i?.['@val'] === 'true'], ref)
        .toEqual(['FF' + style.color.slice(1).toUpperCase(), style.fontSize, style.bold, style.italic])
    }
  } finally {
    await f.dispose()
  }
})
