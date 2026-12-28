// 按人可见范围专项验收（#648，V-10，PRD US-98，按人可见范围设计 §2.4.2、§6.4、§6.5）：图表、仪表盘、报表各走一遍谁能设置、无权
// 提示、撤销数据源授权后的收紧和扩大、引用遮名、所有者降级再加回、名单成员停用、启用、删除。
import { expect, test, type Page } from '@playwright/test'
import { expectNotGranted } from '../support/access'
import { Api, expectError, PASSWORD, seedUser, type User } from '../support/api'
import { targetLogs, type AuditTargetType } from '../support/audit'
import { createSqlDatasetApi, createSyncedSampleDatasource, createTableDatasetApi, sampleTableSqlRef } from '../support/chart'
import { amountSpec } from '../support/crossFilter'
import { createDashboardApi, regionFilter } from '../support/dashboard'
import { ADMIN, uniq } from '../support/env'
import { setAccess } from '../support/grants'
import { createChartApi } from '../support/pivot'
import { createReportApi } from '../support/report'
import { onDatasets, reportSample } from '../support/reportCases'
import { uiLogin } from '../support/ui'
import { draftVisibility, setVisibilityInUi, share, visibilityDialog } from '../support/visibility'
import {
  changeRole, chartResource, expectCannotRead, expectCanRead, expectHiddenInUi, KIND_LABEL, notVisiblePage, oneOfEach,
  searchList, type Kind, type OneOfEach, type Resource,
} from '../support/visibilityCases'

const tag = (page: Page, name: string) => page.locator(`[data-test="${name}"]`)
const TARGET: Record<Kind, AuditTargetType> = { charts: 'CHART', dashboards: 'DASHBOARD', reports: 'REPORT' }

type Person = User & { password: string }
interface Settings { visibility: string; users: { userId: number; enabled: boolean; role: string }[]; version: number }

const visibilityPath = ({ kind, id }: Resource) => `/api/${kind}/${id}/visibility`
async function settings(api: Api, resource: Resource): Promise<Settings> {
  const res = await api.get(visibilityPath(resource))
  expect(res.status(), await res.text()).toBe(200)
  return (await res.json()) as Settings
}
/** Tries to save, with the current version as an ADMIN reads it. */
async function trySave(api: Api, admin: Api, resource: Resource, visibility: string, userIds: number[]) {
  const { version } = await settings(admin, resource)
  return api.put(visibilityPath(resource), { visibility, userIds, version })
}

async function withOneOfEach(prefix: string, run: (f: OneOfEach & {
  admin: Api; ds: { id: number; schema: string }; owner: Person; ownerApi: Api
  person: (role: 'EDITOR' | 'VIEWER') => Promise<{ user: Person; api: Api }>
}) => Promise<void>): Promise<void> {
  const admin = await Api.admin()
  const apis = [admin]
  const person = async (role: 'EDITOR' | 'VIEWER') => {
    const user = await seedUser(admin, role, prefix)
    const api = await Api.login(user.username, user.password)
    apis.push(api)
    return { user, api }
  }
  try {
    const ds = await createSyncedSampleDatasource(admin, 'pg', prefix)
    const { user: owner, api: ownerApi } = await person('EDITOR')
    await run({ ...(await oneOfEach(ownerApi, ds, prefix)), admin, ds, owner, ownerApi, person })
  } finally {
    await Promise.all(apis.map((api) => api.dispose()))
  }
}

test('#648 US-98 Q2、Q4 三类资源：指定后名单上的人能看，名单外的人列表和每个读接口都是同样的无权；只有管理员和所有者能查看、设置范围，名单上的编辑者也不能；移出后立即失效', async ({
  page,
}) => {
  await withOneOfEach('e2e-vlife1-', async ({ admin, ownerApi, person, resources }) => {
    const [editor, viewer, outsider, outsideViewer] = [
      await person('EDITOR'), await person('VIEWER'), await person('EDITOR'), await person('VIEWER'),
    ]
    const listed = [editor.user.id, viewer.user.id].sort((a, b) => a - b)
    for (const resource of resources) {
      await test.step(KIND_LABEL[resource.kind], async () => {
        for (const { api, user } of [editor, viewer]) await expectCannotRead(`指定前的 ${user.role}`, api, resource)
        await share(ownerApi, resource.kind, resource.id, 'SPECIFIC_USERS', listed)
        const before = await settings(ownerApi, resource)
        for (const { api, user } of [editor, viewer]) await expectCanRead(`名单上的 ${user.role}`, api, resource)
        for (const { api, user } of [outsider, outsideViewer]) await expectCannotRead(`名单外的 ${user.role}`, api, resource)
        await expectCanRead('管理员', admin, resource)

        for (const [who, { api }, code] of [
          ['名单上的编辑者', editor, 'FORBIDDEN'], ['名单上的查看者', viewer, 'FORBIDDEN'],
          ['名单外的编辑者', outsider, 'RESOURCE_NOT_VISIBLE'], ['名单外的查看者', outsideViewer, 'FORBIDDEN'],
        ] as const) {
          await test.step(`${who}不能查看、设置范围`, async () => {
            const refused = [await api.get(visibilityPath(resource)), await trySave(api, admin, resource, 'ALL_USERS', [])]
            for (const res of refused) {
              await expectError(res, 403, code)
              expect(await res.text()).not.toContain(viewer.user.username)
            }
          })
        }
        expect(await settings(admin, resource), 'nothing has changed').toEqual(before)
        expect(before.users.map(({ userId }) => userId).sort((a, b) => a - b)).toEqual(listed)
      })
    }

    await test.step('页面：名单上的编辑者看得到，但没有设置入口和人数', async () => {
      await uiLogin(page, editor.user.username, editor.user.password)
      for (const resource of resources) {
        const rows = await searchList(page, resource)
        await expect(rows).toHaveCount(1)
        await expect(rows.locator('[data-test="visibility"]')).toHaveText('指定可见')
        await rows.locator('[data-test="open-view"]').click()
        await expect(tag(page, 'title')).toHaveText(resource.name)
        await expect(tag(page, 'visibility')).toHaveText('指定可见')
        for (const action of ['set-visibility', 'edit', 'enter-edit', 'delete', 'delete-dashboard']) {
          await expect(tag(page, action), action).toHaveCount(0)
        }
      }
    })
    await test.step('选人只列出启用的编辑者和查看者，查看者不能用', async () => {
      const options = async (q: string) => {
        const res = await ownerApi.get(`/api/users/options?q=${encodeURIComponent(q)}`)
        expect(res.status(), await res.text()).toBe(200)
        return ((await res.json()) as { items: object[] }).items
      }
      const { id, username, displayName } = viewer.user
      expect(await options(username)).toEqual([{ id, username, displayName, role: 'VIEWER' }])
      expect(await options(ADMIN.username)).not.toContainEqual(expect.objectContaining({ username: ADMIN.username }))
      await expectError(await viewer.api.get('/api/users/options'), 403, 'FORBIDDEN')
    })
    await test.step('管理员在页面上移出一个人：他的下一个请求就被拒，另一个人不受影响', async () => {
      await tag(page, 'logout').click()
      await uiLogin(page, ADMIN.username, ADMIN.password)
      for (const resource of resources) {
        await page.goto(`/${resource.kind}/${resource.id}`)
        await expect(tag(page, 'visibility')).toHaveText('指定 2 人')
        await setVisibilityInUi(page, page, { remove: [viewer.user.id] })
        await expect(tag(page, 'visibility')).toHaveText('指定 1 人')
        await expectCannotRead('移出名单的查看者', viewer.api, resource)
        await expectCanRead('名单上的编辑者', editor.api, resource)
      }
    })
  })
})

test('#648 US-98 Q2 撤销所有者的数据源授权后：三类资源都不能加人、换人、公开，仍能移人、收紧；报表能取消发布，不能重新发布（名单为空也不行）；纯拼装的仪表盘仍能分享；重新授权后恢复', async ({
  page,
}) => {
  await withOneOfEach('e2e-vlife2-', async ({ admin, ds, owner, ownerApi, person, open, resources }) => {
    const [a, b, c] = [await person('VIEWER'), await person('VIEWER'), await person('VIEWER')]
    for (const { kind, id } of resources) await share(ownerApi, kind, id, 'SPECIFIC_USERS', [a.user.id, b.user.id])
    const pure = await createDashboardApi(ownerApi, [{ chartId: open.id, x: 0, y: 0, w: 6, h: 4 }], [])
    const report = resources.find(({ kind }) => kind === 'reports')!
    await setAccess(admin, ds.id, 'GRANTED', [])

    await uiLogin(page, owner.username, owner.password)
    for (const resource of resources) {
      await test.step(KIND_LABEL[resource.kind], async () => {
        const before = await settings(admin, resource)
        for (const [what, mode, ids] of [
          ['公开', 'ALL_USERS', [a.user.id, b.user.id]],
          ['加人', 'SPECIFIC_USERS', [a.user.id, b.user.id, c.user.id]],
          ['换人', 'SPECIFIC_USERS', [a.user.id, c.user.id]],
        ] as const) {
          await test.step(`${what} → 403`, async () => {
            await expectNotGranted(await trySave(ownerApi, admin, resource, mode, [...ids]), [c.user.username])
          })
        }
        expect(await settings(admin, resource), 'nothing has changed').toEqual(before)
        await expectCannotRead('没加上的人', c.api, resource)

        await page.goto(`/${resource.kind}/${resource.id}`)
        await expect(tag(page, 'visibility')).toHaveText('指定 2 人')
        const dialog = await draftVisibility(page, page, { mode: 'ALL_USERS' })
        await dialog.locator('[data-test="visibility-save"]').click()
        await expect(dialog.locator('[data-test="visibility-not-granted"]'))
          .toContainText(`不能扩大可见范围${resource.kind === 'reports' ? '或发布' : ''}；缩小可见范围仍可保存`)
        // The draft stays, and the same dialog narrows.
        await dialog.locator('[data-test="mode-SPECIFIC_USERS"]').click()
        await dialog.locator(`[data-test="member-remove-${b.user.id}"]`).click()
        await dialog.locator('[data-test="visibility-save"]').click()
        await expect(dialog).toHaveCount(0)
        await expect(tag(page, 'visibility')).toHaveText('指定 1 人')
        await expectCanRead('留在名单上的人', a.api, resource)
        await expectCannotRead('移出名单的人', b.api, resource)
      })
    }

    await test.step('公开着的也能收紧，收紧后不能再公开', async () => {
      for (const resource of resources) {
        expect((await trySave(admin, admin, resource, 'ALL_USERS', [])).status()).toBe(200)
        await expectCanRead('公开后', c.api, resource)
        expect((await trySave(ownerApi, admin, resource, 'SPECIFIC_USERS', [])).status(), KIND_LABEL[resource.kind]).toBe(200)
        await expectCannotRead('收紧后', c.api, resource)
        await expectNotGranted(await trySave(ownerApi, admin, resource, 'ALL_USERS', []))
      }
    })
    await test.step('报表：取消发布可以，重新发布不行', async () => {
      expect((await trySave(ownerApi, admin, report, 'UNPUBLISHED', [])).status()).toBe(200)
      await expectNotGranted(await trySave(ownerApi, admin, report, 'SPECIFIC_USERS', []))
      await expectNotGranted(await trySave(ownerApi, admin, report, 'ALL_USERS', []))
      expect((await settings(admin, report)).visibility).toBe('UNPUBLISHED')
    })
    await test.step('没有筛选器和联动的仪表盘：能加人、能公开', async () => {
      await share(ownerApi, 'dashboards', pure.id, 'SPECIFIC_USERS', [c.user.id])
      expect((await c.api.get(`/api/dashboards/${pure.id}`)).status()).toBe(200)
      await share(ownerApi, 'dashboards', pure.id, 'ALL_USERS', [])
      expect((await b.api.get(`/api/dashboards/${pure.id}`)).status()).toBe(200)
    })
    await setAccess(admin, ds.id, 'GRANTED', [owner.id])
    for (const resource of resources) {
      expect((await trySave(ownerApi, admin, resource, 'SPECIFIC_USERS', [c.user.id])).status(), KIND_LABEL[resource.kind]).toBe(200)
      await expectCanRead('重新授权后加上的人', c.api, resource)
    }
  })
})

test('#648 US-98 Q5 引用遮名：删数据集、删图表的 409 照常计数，别人受限的图表、仪表盘、报表只写“无权查看的……”和所有者、不能点；加入名单后显示真名能跳转；SQL 数据集删字段的 422 管理员看到真名', async ({
  page,
}) => {
  await withOneOfEach('e2e-vlife3-', async ({ admin, ds, owner, ownerApi, person, orders }) => {
    // `reader` owns a dataset and a chart. What `owner` made with them is out of reach for `reader`.
    const { user: reader, api: readerApi } = await person('EDITOR')
    const target = await createTableDatasetApi(readerApi, ds.id, ds.schema, 'sales_orders')
    const regions = await createTableDatasetApi(ownerApi, ds.id, ds.schema, 'regions')
    const own = await createChartApi(readerApi, 'e2e-vlife3-own-', amountSpec(target, 'TABLE', ['region']))
    await share(readerApi, 'charts', own.id, 'SPECIFIC_USERS', [owner.id])
    const secret = (name: string) => uniq(`裁员计划${name}-`)
    const using = async (dataset: typeof target) => {
      const hiddenChart = await createChartApi(ownerApi, secret('图表'), amountSpec(dataset, 'TABLE', ['region']))
      const created = await ownerApi.post('/api/dashboards', {
        name: secret('仪表盘'), description: null, layout: [{ chartId: own.id, x: 0, y: 0, w: 6, h: 4 }], filters: [regionFilter(dataset)],
      })
      expect(created.status(), await created.text()).toBe(201)
      const hiddenReport = await createReportApi(ownerApi,
        onDatasets(reportSample('valid/t1-with-parameter').template, { orders: dataset, regions }), secret('报表'))
      await share(ownerApi, 'reports', hiddenReport.id, 'SPECIFIC_USERS', [])
      return [['CHART', hiddenChart], ['DASHBOARD', (await created.json()) as { id: number; name: string }], ['REPORT', hiddenReport]] as const
    }
    const hidden = await using(target)
    const [, [, hiddenBoard]] = hidden
    const MASKED = { CHART: '（无权查看的图表）', DASHBOARD: '（无权查看的仪表盘）', REPORT: '（无权查看的报表）' }
    const ref = (type: keyof typeof MASKED, { id, name }: { id: number; name: string }, by: Person, accessible: boolean) =>
      ({ type, id, name: accessible ? name : MASKED[type], ownerId: by.id, ownerName: by.displayName, accessible })
    const inUse = async (api: Api, path: string) => {
      const res = await api.delete(path)
      const { details } = await expectError(res, 409, 'RESOURCE_IN_USE')
      return { details, text: await res.text() }
    }
    const ownRef = ref('CHART', own, reader, true)

    const ofDataset = await inUse(readerApi, `/api/datasets/${target.id}`)
    expect(ofDataset.details).toMatchObject({
      total: 4, references: [ownRef, ...hidden.map(([type, resource]) => ref(type, resource, owner, false))],
    })
    expect(ofDataset.text).not.toContain('裁员')
    const ofChart = await inUse(readerApi, `/api/charts/${own.id}`)
    expect(ofChart.details).toMatchObject({ total: 1, references: [ref('DASHBOARD', hiddenBoard, owner, false)] })
    expect(ofChart.text).not.toContain('裁员')
    expect((await inUse(admin, `/api/datasets/${target.id}`)).details).toMatchObject({
      total: 4, references: [ownRef, ...hidden.map(([type, resource]) => ref(type, resource, owner, true))],
    })

    await uiLogin(page, reader.username, reader.password)
    const refuse = async (kind: 'datasets' | 'charts', { id, name }: { id: number; name: string }) => {
      await page.goto(`/${kind}`)
      await page.locator('input[data-test="list-search"], [data-test="list-search"] input').fill(name)
      await page.locator(`[data-test="actions-${id}"] [data-test="delete"]`).click()
      await page.getByRole('dialog').getByRole('button', { name: '删除', exact: true }).click()
      const dialog = tag(page, 'references-dialog')
      await expect(dialog).toBeVisible()
      return dialog
    }
    await test.step('弹窗：计入总数，不能点，有所有者', async () => {
      const dialog = await refuse('datasets', target)
      await expect(dialog.locator('[data-test="references-total"]')).toContainText('共 4 项引用')
      await expect(dialog.locator('[data-test="reference-masked"]')).toHaveText(Object.values(MASKED))
      await expect(dialog.locator('[data-test="reference-link"]')).toHaveText([own.name])
      const items = dialog.locator('[data-test="reference-item"]').filter({ hasText: '无权查看的' })
      await expect(items).toHaveCount(3)
      await expect(items.locator('[data-test="reference-owner"]')).toHaveText(Array(3).fill(owner.displayName))
      await expect(items.getByRole('button')).toHaveCount(0)
      await expect(items.getByRole('link')).toHaveCount(0)
      const ofOwn = await refuse('charts', own)
      await expect(ofOwn.locator('[data-test="references-total"]')).toContainText('共 1 项引用')
      await expect(ofOwn.locator('[data-test="reference-masked"]')).toHaveText([MASKED.DASHBOARD])
      await expect(ofOwn.locator('[data-test="reference-link"]')).toHaveCount(0)
    })
    await test.step('加入名单后：真名，能跳转', async () => {
      for (const [type, { id }] of hidden) {
        await share(ownerApi, ({ CHART: 'charts', DASHBOARD: 'dashboards', REPORT: 'reports' } as const)[type], id, 'SPECIFIC_USERS', [reader.id])
      }
      const dialog = await refuse('datasets', target)
      await expect(dialog.locator('[data-test="reference-link"]')).toHaveText([own.name, ...hidden.map(([, { name }]) => name)])
      await expect(dialog.locator('[data-test="reference-masked"]')).toHaveCount(0)
      await dialog.locator('[data-test="reference-link"]').filter({ hasText: hiddenBoard.name }).click()
      await expect(page).toHaveURL(new RegExp(`/dashboards/${hiddenBoard.id}$`))
      await expect(tag(page, 'title')).toHaveText(hiddenBoard.name)
    })

    await test.step('422：编辑者不能调；管理员看到受限内容的真名', async () => {
      const sales = sampleTableSqlRef('pg', 'sales_orders')
      const columns = orders.fields.map(({ columnName }) => columnName).filter((name) => /^\w+$/.test(name))
      const sql = await createSqlDatasetApi(admin, ds.id, `SELECT ${columns.join(', ')} FROM ${sales}`)
      const restricted = await using(sql)
      const dropRegion = { sql: `SELECT ${columns.filter((name) => name !== 'region').join(', ')} FROM ${sales}`, version: sql.version }
      await expectError(await ownerApi.put(`/api/datasets/${sql.id}/sql`, dropRegion), 403, 'FORBIDDEN')
      const error = await expectError(await admin.put(`/api/datasets/${sql.id}/sql`, dropRegion), 422, 'DATASET_FIELD_IN_USE')
      expect(error.details).toMatchObject({
        total: 3, fields: [{ columnName: 'region' }], references: restricted.map(([type, resource]) => ref(type, resource, owner, true)),
      })
    })
  })
})

test('#648 US-98 Q6 所有者降为查看者：三类受限内容下一个请求起都看不到；管理员在页面上把他加回名单后只能看、不能改；草稿报表加回也看不到；升回编辑者后不靠名单恢复', async ({
  page, browser,
}) => {
  await withOneOfEach('e2e-vlife4-', async ({ admin, owner, ownerApi, resources }) => {
    const report = resources.find(({ kind }) => kind === 'reports')!
    const ownerPage = await browser.newPage()
    try {
      await uiLogin(ownerPage, owner.username, owner.password)
      for (const resource of resources) await expectCanRead('所有者', ownerApi, resource)
      await ownerPage.goto(`/${report.kind}/${report.id}`)
      await expect(tag(ownerPage, 'title')).toHaveText(report.name)
      await changeRole(admin, owner, 'VIEWER')
      // The same session, and a page that is still open.
      for (const resource of resources) await expectCannotRead('降为查看者的所有者', ownerApi, resource)
      await tag(ownerPage, 'refresh').click()
      await expect(notVisiblePage(ownerPage, 'reports')).toBeVisible()
      for (const resource of resources) await expectHiddenInUi(ownerPage, resource)

      await uiLogin(page, ADMIN.username, ADMIN.password)
      for (const resource of resources) {
        await test.step(`${KIND_LABEL[resource.kind]}：加回名单`, async () => {
          await page.goto(`/${resource.kind}/${resource.id}`)
          await expect(tag(page, 'visibility')).toHaveText('仅自己')
          const dialog = await draftVisibility(page, page, { add: [owner.username] })
          await expect(dialog.locator(`[data-test="user-option-${owner.id}"]`)).toContainText('原所有者，当前为查看者')
          await expect(dialog.locator(`[data-test="member-${owner.id}"]`)).toContainText('原所有者，当前为查看者')
          await dialog.locator('[data-test="visibility-save"]').click()
          await expect(dialog).toHaveCount(0)
          await expectCanRead('加回名单的原所有者', ownerApi, resource)

          await ownerPage.goto(`/${resource.kind}/${resource.id}`)
          await expect(tag(ownerPage, 'title')).toHaveText(resource.name)
          await expect(tag(ownerPage, 'visibility')).toHaveText('指定可见')
          for (const action of ['set-visibility', 'edit', 'enter-edit', 'delete', 'delete-dashboard']) {
            await expect(tag(ownerPage, action), action).toHaveCount(0)
          }
          await expectError(await ownerApi.get(visibilityPath(resource)), 403, 'FORBIDDEN')
          await expectError(await trySave(ownerApi, admin, resource, 'ALL_USERS', []), 403, 'FORBIDDEN')
          await expectError(await ownerApi.delete(`/api/${resource.kind}/${resource.id}`), 403, 'FORBIDDEN')
        })
      }
      await test.step('草稿报表：在名单上也看不到', async () => {
        await share(admin, 'reports', report.id, 'UNPUBLISHED', [owner.id])
        await expectCannotRead('名单上的原所有者', ownerApi, report)
      })
      await changeRole(admin, owner, 'EDITOR')
      for (const resource of resources) {
        await share(admin, resource.kind, resource.id, 'SPECIFIC_USERS', [])
        await expectCanRead('升回编辑者的所有者', ownerApi, resource)
        expect((await settings(ownerApi, resource)).users).toEqual([])
      }
    } finally {
      await ownerPage.close()
    }
  })
})

test('#648 US-98 名单成员停用：会话失效、名单保留并标出、不能新加；启用后恢复；升为管理员后标出；删除不受名单阻挡、三张名单自动清掉；同名新用户看不到', async ({
  page,
}) => {
  await withOneOfEach('e2e-vlife5-', async ({ admin, owner, ownerApi, person, open, resources }) => {
    const [member, stays] = [await person('VIEWER'), await person('VIEWER')]
    const { user } = member
    for (const { kind, id } of resources) await share(ownerApi, kind, id, 'SPECIFIC_USERS', [user.id, stays.user.id])
    for (const resource of resources) await expectCanRead('名单成员', member.api, resource)
    const toggle = async (action: 'enable' | 'disable') => {
      const res = await admin.post(`/api/users/${user.id}/${action}`)
      expect(res.ok(), `${action}: ${await res.text()}`).toBe(true)
    }
    const listed = async (resource: Resource) => (await settings(ownerApi, resource)).users.map(({ userId, enabled, role }) => ({ userId, enabled, role }))
    /** Opens the dialog as the owner and gives the entry of the member. */
    const entry = async (resource: Resource) => {
      await page.goto(`/${resource.kind}/${resource.id}`)
      await tag(page, 'set-visibility').click()
      return visibilityDialog(page).locator(`[data-test="member-${user.id}"]`)
    }
    await uiLogin(page, owner.username, owner.password)

    await toggle('disable')
    for (const { id, kind } of resources) await expectError(await member.api.get(`/api/${kind}/${id}`), 401, 'UNAUTHENTICATED')
    for (const resource of resources) {
      await test.step(`${KIND_LABEL[resource.kind]}：停用的成员留在名单上`, async () => {
        expect(await listed(resource)).toContainEqual({ userId: user.id, enabled: false, role: 'VIEWER' })
        await expect((await entry(resource)).locator('[data-test="member-tag"]')).toHaveText(['已停用'])
        await expect(tag(page, 'visibility')).toHaveText('指定 2 人')
        // Somebody else is removed, the member stays.
        await visibilityDialog(page).locator(`[data-test="member-remove-${stays.user.id}"]`).click()
        await tag(page, 'visibility-save').click()
        await expect(visibilityDialog(page)).toHaveCount(0)
        await expect(tag(page, 'visibility')).toHaveText('指定 1 人')
      })
    }
    await test.step('停用的人不能新加，也搜不到', async () => {
      const refused = await expectError(await trySave(ownerApi, admin, chartResource(open), 'SPECIFIC_USERS', [user.id]), 400, 'VALIDATION_FAILED')
      expect(refused.fieldErrors).toEqual([expect.objectContaining({ field: 'userIds[0]', code: 'INVALID_VALUE' })])
      const options = await ownerApi.get(`/api/users/options?q=${encodeURIComponent(user.username)}`)
      expect(await options.json()).toMatchObject({ items: [], total: 0 })
    })

    await toggle('enable')
    const again = await Api.login(user.username, PASSWORD)
    try {
      for (const resource of resources) await expectCanRead('重新启用的成员', again, resource)
    } finally {
      await again.dispose()
    }
    await changeRole(admin, user, 'ADMIN')
    await expect((await entry(resources[0])).locator('[data-test="member-tag"]')).toHaveText(['当前是管理员，默认可见'])
    await changeRole(admin, user, 'VIEWER')

    await test.step('删除成员：名单清掉，不另记可见范围的审计', async () => {
      const changes = async () => Promise.all(resources.map(async ({ kind, id }) =>
        (await targetLogs(admin, TARGET[kind], id)).filter(({ action }) => action === `${TARGET[kind]}_VISIBILITY_CHANGED`).length))
      const before = await changes()
      expect(before.every((count) => count > 0)).toBe(true)
      expect((await admin.delete(`/api/users/${user.id}`)).status()).toBe(204)
      for (const resource of resources) expect(await listed(resource), KIND_LABEL[resource.kind]).toEqual([])
      expect(await changes()).toEqual(before)
    })
    const namesake = await admin.createUser({ username: user.username, displayName: user.displayName, role: 'VIEWER', password: PASSWORD })
    expect(namesake.id).not.toBe(user.id)
    const namesakeApi = await Api.login(user.username, PASSWORD)
    try {
      for (const resource of resources) await expectCannotRead('同名新用户', namesakeApi, resource)
    } finally {
      await namesakeApi.dispose()
    }
  })
})
