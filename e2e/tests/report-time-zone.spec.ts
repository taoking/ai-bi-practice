// 报表的“今天”按服务器时区（#582，PRD US-97，架构 §2.8.6）：参数栏预填、表格里的文字、导出文件用同一天，与浏览器时区无关。
import { expect, test } from '@playwright/test'
import { Api, seedUser } from '../support/api'
import { SERVER_TIME_ZONE, serverDay, uniq } from '../support/env'
import { createReportApi, readReportTable } from '../support/report'
import { publishReport } from '../support/reportCases'
import { dateRange, downloadReport, openReportView, parameterItem, previewInDesigner } from '../support/reportDesigner'
import { uiLogin } from '../support/ui'

// 25 hours behind the server (.env.e2e): the dates differ at any time of the day.
const BROWSER_TIME_ZONE = 'Pacific/Pago_Pago'
test.use({ timezoneId: BROWSER_TIME_ZONE })

test('#582 US-97 浏览器和服务器日期不同时，“今天”在设计页提示、参数栏预填、表格文字和导出文件里都是服务器的日期', async ({ page }) => {
  const admin = await Api.admin()
  const owner = await seedUser(admin, 'EDITOR', 'e2e-rtz-')
  const viewer = await seedUser(admin, 'VIEWER', 'e2e-rtz-')
  const ownerApi = await Api.login(owner.username, owner.password)
  try {
    const report = await createReportApi(ownerApi, {
      templateVersion: 1,
      rowCount: 1,
      columnCount: 1,
      parameters: [{ id: 'p-days', name: '日期', type: 'DATE_RANGE', defaultValue: { mode: 'RELATIVE', preset: 'TODAY' } }],
      sources: [],
      cells: [{
        id: 'c-a1', row: 1, column: 1,
        content: { type: 'TEXT', text: '', parts: [{ type: 'LITERAL', text: '日期：' }, { type: 'PARAMETER', parameterId: 'p-days' }] },
      }],
    }, uniq('今天-'))
    await publishReport(ownerApi, report.id)

    // Midnight on the server may pass during the test: both days are right then, otherwise there is only one.
    const before = serverDay()
    const seen: Record<string, string[]> = {}
    const daysIn = (text: string | null): string[] => text?.match(/\d{4}-\d\d-\d\d/g) ?? []

    // Straight from the login page into the designer: the zone comes from the answer to the login.
    await uiLogin(page, owner.username, owner.password, `/reports/${report.id}/edit`)
    const browser = await page.evaluate(() => ({
      zone: Intl.DateTimeFormat().resolvedOptions().timeZone,
      day: new Intl.DateTimeFormat('sv-SE', { dateStyle: 'short' }).format(new Date()),
    }))
    expect(browser.zone).toBe(BROWSER_TIME_ZONE)
    const hint = page.locator('[data-test="parameter-default-preset-hint"]')
    await expect(hint).toContainText(`按服务器时区（${SERVER_TIME_ZONE}）计算`)
    seen['designer hint'] = daysIn(await hint.textContent())
    const preview = await previewInDesigner(page)
    seen['preview text'] = daysIn((await readReportTable(preview)).matrix[0][0])
    seen['preview parameter'] = await dateRange(preview.locator('[data-test="report-parameter"]'))
    await page.locator('[data-test="logout"]').click()
    await expect(page).toHaveURL(/\/login/)

    // Opened by its address after the login: the zone comes from `GET /api/auth/me`.
    await uiLogin(page, viewer.username, viewer.password)
    const body = await openReportView(page, report.id)
    seen['view parameter'] = await dateRange(parameterItem(page, '日期'))
    seen['view text'] = daysIn((await readReportTable(body)).matrix[0][0])
    const file = await downloadReport(page)
    seen['file text'] = daysIn(file.table.matrix[0][0])
    seen['file query time'] = [file.generatedDay]

    const serverDays = [before, serverDay()]
    expect(serverDays, 'the browser is on another day').not.toContain(browser.day)
    for (const [where, days] of Object.entries(seen)) {
      expect(days.length, `dates in ${where}`).toBeGreaterThan(0)
      for (const day of days) expect(serverDays, `${where}: ${days.join(' ~ ')}`).toContain(day)
    }
  } finally {
    await Promise.all([ownerApi.dispose(), admin.dispose()])
  }
})
