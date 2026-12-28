// Audit log page (PRD US-93, CR-005 §3.7): columns, expanded row, filters, paging.
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { ElDatePicker, ElPagination, ElSelect } from 'element-plus'
import { ApiError } from '../../../api/errors'
import type { AuditLogPage } from '../../../api/types'
import { auditLogPage } from '../../../test/fixtures/auditLogs'
import { formatDateTimeSeconds } from '../../../utils/format'
import AuditLogView from '../AuditLogView.vue'

const { listAuditLogs, handleApiError, copyText } = vi.hoisted(() => ({
  listAuditLogs: vi.fn(),
  handleApiError: vi.fn(),
  copyText: vi.fn(),
}))
vi.mock('../../../api/endpoints/auditLogs', () => ({ listAuditLogs }))
vi.mock('../../../utils/handleError', () => ({ handleApiError }))
vi.mock('../../../utils/clipboard', () => ({ copyText }))

const DEFAULTS = { page: 1, size: 20, sort: 'occurredAt,desc' }
const DAYS = ['2026-12-20', '2026-12-22']
const RANGE = {
  from: new Date(2026, 11, 20).toISOString(),
  to: new Date(2026, 11, 23).toISOString(),
}

async function mountView(): Promise<VueWrapper> {
  const wrapper = mount(AuditLogView, { attachTo: document.body })
  await flushPromises()
  return wrapper
}

async function setDays(wrapper: VueWrapper, days: string[] | null) {
  wrapper.getComponent(ElDatePicker).vm.$emit('update:modelValue', days)
  await flushPromises()
}

/** `index`: 0 = action, 1 = target type. */
async function select(wrapper: VueWrapper, index: number, value: string | undefined) {
  wrapper.findAllComponents(ElSelect)[index].vm.$emit('update:modelValue', value)
  await flushPromises()
}

async function expand(wrapper: VueWrapper, row: number) {
  await wrapper.findAll('.el-table__expand-icon')[row].trigger('click')
  await flushPromises()
  return wrapper.get('[data-test="audit-details"]')
}

function lastQuery() {
  return listAuditLogs.mock.lastCall?.[0]
}

beforeEach(() => {
  for (const fn of [listAuditLogs, handleApiError, copyText]) fn.mockReset()
  listAuditLogs.mockResolvedValue(auditLogPage)
  document.body.innerHTML = ''
})

describe('AuditLogView: table', () => {
  it('lists time, actor, action, target and IP, newest first', async () => {
    const wrapper = await mountView()

    expect(listAuditLogs).toHaveBeenCalledExactlyOnceWith(DEFAULTS, expect.any(AbortSignal))
    const rows = wrapper.findAll('.el-table__body tr').map((tr) => tr.findAll('td').slice(1).map((td) => td.text()))
    const time = (i: number) => formatDateTimeSeconds(auditLogPage.items[i].occurredAt)
    expect(rows).toEqual([
      [time(0), 'admin（管理员）', '修改数据源', '数据源「示例库」', '10.0.0.8'],
      [time(1), '未登录', '登录失败', '—', '10.0.0.9'],
      [time(2), '系统', '清理到期审计日志', '—', '—'],
      [time(3), 'editor（编辑者）', 'WIDGET_SENT', 'WIDGET「<img src=x onerror=alert(1)>」', '10.0.0.8'],
      [time(4), 'editor（编辑者）', '登出', '—', '10.0.0.8'],
    ])
  })

  it('does not link targets, and renders names as text', async () => {
    const wrapper = await mountView()
    expect(wrapper.find('.el-table__body a').exists()).toBe(false)
    expect(wrapper.find('.el-table__body img').exists()).toBe(false)
  })

  it('sorts by time only, switching between newest and oldest first', async () => {
    const wrapper = await mountView()
    expect(wrapper.findAll('th.is-sortable').map((th) => th.text())).toEqual(['时间'])
    await wrapper.get('th.is-sortable').trigger('click')
    await flushPromises()
    expect(lastQuery()).toEqual({ ...DEFAULTS, sort: 'occurredAt,asc' })
    await wrapper.get('th.is-sortable').trigger('click')
    await flushPromises()
    expect(lastQuery()).toEqual(DEFAULTS)
  })
})

describe('AuditLogView: expanded row', () => {
  it('shows the details and copies the request ID', async () => {
    copyText.mockResolvedValue(true)
    const details = await expand(await mountView(), 0)

    expect(details.get('[data-test="detail-changedFields"]').text()).toBe('主机、密码')
    expect(details.get('[data-test="detail-changes"]').text()).toBe('主机：db-a → db-b')
    expect(details.get('[data-test="request-id"]').text()).toBe('req-5')
    await details.get('[data-test="copy-request-id"]').trigger('click')
    await flushPromises()
    expect(copyText).toHaveBeenCalledExactlyOnceWith('req-5')
    expect(details.get('[data-test="copy-request-id"]').text()).toBe('已复制')
  })

  it('says so when copying fails', async () => {
    copyText.mockResolvedValue(false)
    const details = await expand(await mountView(), 0)
    await details.get('[data-test="copy-request-id"]').trigger('click')
    await flushPromises()
    expect(details.get('[data-test="copy-request-id"]').text()).toBe('复制失败，请手动选择')
  })

  it('without a request ID (system action): a dash and no copy button', async () => {
    const details = await expand(await mountView(), 2)
    expect(details.findAll('dd').at(-1)?.text()).toBe('—')
    expect(details.find('[data-test="copy-request-id"]').exists()).toBe(false)
  })

  it('shows unknown details keys as they are, as text', async () => {
    const details = await expand(await mountView(), 3)
    expect(details.findAll('dt').map((dt) => dt.text())).toEqual(['channel', 'retry', '请求 ID'])
    expect(details.get('[data-test="detail-channel"]').text()).toBe('<b>mail</b>')
    expect(details.find('b').exists()).toBe(false)
    expect(details.get('[data-test="detail-retry"]').text()).toBe('{"count":2}')
  })

  it('empty details: says there are none', async () => {
    const details = await expand(await mountView(), 4)
    expect(details.get('[data-test="details-empty"]').text()).toBe('无')
  })
})

describe('AuditLogView: filters', () => {
  it('sends the days as UTC times ending in Z, the end exclusive', async () => {
    const wrapper = await mountView()
    await setDays(wrapper, DAYS)

    expect(lastQuery()).toEqual({ ...DEFAULTS, ...RANGE })
    expect(lastQuery().from).toMatch(/:\d\d\.\d{3}Z$/)
    expect(lastQuery().to).toMatch(/:\d\d\.\d{3}Z$/)
  })

  it('combines the filters, keeps them when paging, and goes back to page 1 when one changes', async () => {
    listAuditLogs.mockResolvedValue({ ...auditLogPage, total: 60 } satisfies AuditLogPage)
    const wrapper = await mountView()
    await setDays(wrapper, DAYS)
    await select(wrapper, 0, 'DATASET_UPDATED')
    const both = { ...DEFAULTS, ...RANGE, action: 'DATASET_UPDATED' }
    expect(lastQuery()).toEqual(both)

    wrapper.getComponent(ElPagination).vm.$emit('update:current-page', 3)
    await flushPromises()
    expect(lastQuery()).toEqual({ ...both, page: 3 })

    await select(wrapper, 1, 'DATASET')
    expect(lastQuery()).toEqual({ ...both, targetType: 'DATASET' })
  })

  it('offers every action and target type by name', async () => {
    const wrapper = await mountView()
    const [actions, targets] = wrapper
      .findAllComponents(ElSelect)
      .map((s) => s.findAllComponents({ name: 'ElOption' }).map((o) => o.props('label')))
    expect(actions).toHaveLength(38)
    expect(actions).toEqual(expect.arrayContaining(['修改图表可见范围', '修改仪表盘可见范围', '修改报表可见范围']))
    expect(actions).toContain('同步元数据结束')
    expect(actions).toContain('发布报表')
    expect(actions).toContain('取消发布报表')
    expect(actions).toContain('导出报表')
    expect(targets).toEqual(['用户', '数据源', '数据集', '图表', '仪表盘', '报表'])
  })

  it('a cleared control drops only its own parameter; "清除筛选" drops them all', async () => {
    const wrapper = await mountView()
    expect(wrapper.find('[data-test="filter-reset"]').exists()).toBe(false)
    await setDays(wrapper, DAYS)
    await select(wrapper, 0, 'LOGOUT')
    await setDays(wrapper, null)
    expect(lastQuery()).toEqual({ ...DEFAULTS, action: 'LOGOUT' })

    await select(wrapper, 1, 'USER')
    await wrapper.get('[data-test="filter-reset"]').trigger('click')
    await flushPromises()
    expect(lastQuery()).toEqual(DEFAULTS)
    expect(wrapper.find('[data-test="filter-reset"]').exists()).toBe(false)
  })

  it('searches by actor or target name together with the filters', async () => {
    const wrapper = await mountView()
    await select(wrapper, 1, 'CHART')
    const box = wrapper.get('input[data-test="list-search"]')
    expect(box.attributes('placeholder')).toBe('按操作者用户名或对象名称搜索')
    await box.setValue('销售')
    await vi.waitFor(() => expect(lastQuery()).toEqual({ ...DEFAULTS, targetType: 'CHART', q: '销售' }))
  })

  it('no match: says so instead of "none yet"', async () => {
    listAuditLogs.mockResolvedValue({ items: [], page: 1, size: 20, total: 0 } satisfies AuditLogPage)
    const wrapper = await mountView()
    expect(wrapper.get('[data-test="list-empty"]').text()).toContain('还没有审计记录')
    await select(wrapper, 0, 'LOGOUT')
    expect(wrapper.get('[data-test="list-empty"]').text()).toContain('没有符合筛选条件的审计记录')
  })

  it('a failed request puts the filters back to those of the rows still shown', async () => {
    const wrapper = await mountView()
    await select(wrapper, 0, 'LOGOUT')
    const error = new ApiError(500, { code: 'INTERNAL_ERROR', message: '服务器错误' })
    listAuditLogs.mockRejectedValueOnce(error)
    await select(wrapper, 0, 'LOGIN_FAILED')

    expect(handleApiError).toHaveBeenCalledExactlyOnceWith(error)
    expect(wrapper.findAllComponents(ElSelect)[0].props('modelValue')).toBe('LOGOUT')
    expect(wrapper.findAll('.el-table__body tr')).toHaveLength(5)
  })

  it('a request aborted while its successor is pending leaves the new filters alone', async () => {
    const wrapper = await mountView()
    // Like fetch: rejects as soon as the next request aborts it.
    listAuditLogs.mockImplementationOnce(
      (_query: unknown, signal: AbortSignal) =>
        new Promise((_, reject) => signal.addEventListener('abort', () => reject(signal.reason))),
    )
    listAuditLogs.mockReturnValueOnce(new Promise(() => {}))
    await select(wrapper, 0, 'LOGOUT')
    await select(wrapper, 0, 'LOGIN_FAILED')

    expect(lastQuery()).toEqual({ ...DEFAULTS, action: 'LOGIN_FAILED' })
    expect(wrapper.findAllComponents(ElSelect)[0].props('modelValue')).toBe('LOGIN_FAILED')
    expect(handleApiError).not.toHaveBeenCalled()
  })

  it('a superseded request that still succeeds does not count as shown when the next one fails', async () => {
    const wrapper = await mountView()
    await select(wrapper, 0, 'USER_CREATED')
    let succeed!: (page: AuditLogPage) => void
    let fail!: (e: unknown) => void
    listAuditLogs.mockReturnValueOnce(new Promise((resolve) => (succeed = resolve)))
    listAuditLogs.mockReturnValueOnce(new Promise((_, reject) => (fail = reject)))
    await select(wrapper, 0, 'LOGOUT')
    await select(wrapper, 0, 'LOGIN_FAILED')
    succeed(auditLogPage)
    await flushPromises()
    fail(new ApiError(500, { code: 'INTERNAL_ERROR', message: '服务器错误' }))
    await flushPromises()

    expect(handleApiError).toHaveBeenCalledOnce()
    expect(wrapper.findAllComponents(ElSelect)[0].props('modelValue')).toBe('USER_CREATED')
  })
})
