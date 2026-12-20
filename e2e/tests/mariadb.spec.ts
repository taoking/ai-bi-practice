import { expect, test } from '@playwright/test'
import { Api, expectError } from '../support/api'
import { buildRegionAmountBarSpec, createSyncedSampleDatasource, createTableDatasetApi } from '../support/chart'
import { EXPECTED, sampleDb, uniq } from '../support/env'

for (const [db, type] of [['mysql', 'MARIADB'], ['mariadb', 'MYSQL']] as const) {
  test(`#333 US-15a ${type} 连接 sample-${db}：测试及保存均报告 VENDOR_MISMATCH`, async () => {
    const admin = await Api.admin()
    const { expected: _e, ...target } = sampleDb(db, 'reader')
    const conn = { ...target, type }
    const probe = await admin.post('/api/datasources/connection-test', conn)
    expect(probe.status()).toBe(200)
    expect(await probe.json()).toMatchObject({ success: false, failure: { reason: 'VENDOR_MISMATCH' } })
    const err = await expectError(
      await admin.post('/api/datasources', { ...conn, name: uniq('mismatch-'), timezone: 'UTC' }),
      422, 'DATASOURCE_CONNECTION_FAILED',
    )
    expect(err.details?.reason).toBe('VENDOR_MISMATCH')
    await admin.dispose()
  })
}

for (const timezone of ['UTC', 'Asia/Shanghai'] as const) {
  test(`#333 US-15a MariaDB ${timezone}：付款时间按月统计，升降序均空值最后`, async () => {
    const admin = await Api.admin()
    const ds = await createSyncedSampleDatasource(admin, 'mariadb', 'monthly-', timezone)
    const dataset = await createTableDatasetApi(admin, ds.id, ds.schema, 'sales_orders')
    const paid = dataset.fields.find((f) => f.columnName === 'paid_at')!.id
    const order = dataset.fields.find((f) => f.columnName === 'order_id')!.id
    const sales = EXPECTED.sales_orders
    const months = sales.paid_at.by_month[timezone].map((r) => [r.month, r.orders])
    for (const direction of ['ASC', 'DESC']) {
      const spec = {
        ...buildRegionAmountBarSpec(dataset),
        dimensions: [{ fieldId: paid, timeGrain: 'MONTH' }],
        measures: [{ fieldId: order, aggregation: 'COUNT' }],
        sorts: [{ fieldId: paid, direction }],
      }
      const res = await admin.post('/api/charts/preview', { spec })
      expect(res.status(), await res.text()).toBe(200)
      const expected = direction === 'ASC' ? months : [...months].reverse()
      expect((await res.json()).rows).toEqual([...expected, [null, sales.null_counts.paid_at]])
    }
    await admin.dispose()
  })
}
