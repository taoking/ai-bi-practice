// What VisibilityDialog says about a dashboard (#644, PRD US-98, 按人可见范围设计 §8.1).
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { ApiError } from '../../../api/errors'
import type { Dashboard, DashboardChartSummary } from '../../../api/types'
import { salesDashboard } from '../../../test/fixtures/dashboards'
import { DASHBOARD_RISK_NOTICE } from '../../../utils/datasourceAccess'
import DashboardVisibilityNotice from '../DashboardVisibilityNotice.vue'

const api = vi.hoisted(() => ({ getDashboard: vi.fn() }))
vi.mock('../../../api/endpoints/dashboards', () => api)

const [bar, table, kpi] = salesDashboard.charts
const open = (c: DashboardChartSummary): DashboardChartSummary => ({ ...c, visibility: 'ALL_USERS' })
const limited = (c: DashboardChartSummary): DashboardChartSummary => ({ ...c, visibility: 'SPECIFIC_USERS' })
const hidden = (c: DashboardChartSummary): DashboardChartSummary =>
  ({ ...c, accessible: false, name: null, chartType: null, datasetId: null })
const plain: Dashboard = { ...salesDashboard, filters: [], charts: [open(bar), open(table), open(kpi)] }

let wrapper: VueWrapper
type Draft = { charts: DashboardChartSummary[]; publishesConditions: boolean }
async function mountNotice(dashboard: Dashboard | ApiError | null, draft?: Draft): Promise<void> {
  if (dashboard instanceof ApiError) api.getDashboard.mockRejectedValueOnce(dashboard)
  else if (dashboard) api.getDashboard.mockResolvedValueOnce(dashboard)
  else api.getDashboard.mockReturnValueOnce(new Promise(() => {}))
  wrapper = mount(DashboardVisibilityNotice, { props: { dashboardId: 10, draft } })
  await flushPromises()
}
const find = (name: string) => wrapper.find(`[data-test="${name}"]`)
const lastHint = () => wrapper.emitted('refusal-hint')?.at(-1)
const names = () => wrapper.findAll('[data-test="visibility-limited-chart"]').map((n) => n.text())

beforeEach(() => vi.clearAllMocks())
afterEach(() => wrapper.unmount())

describe('DashboardVisibilityNotice', () => {
  const crossFilter = { fields: [{ fieldId: 101 }], excludedChartIds: [], stale: false }
  const [first, ...others] = plain.layout
  it.each<[string, Dashboard, boolean]>([
    ['with filters', { ...plain, filters: salesDashboard.filters }, true],
    ['with a cross filter', { ...plain, layout: [{ ...first, crossFilter }, ...others] }, true],
    ['with neither', plain, false],
  ])('warns about the values that %s are open', async (_name, dashboard, shown) => {
    await mountNotice(dashboard)
    expect(find('visibility-conditions-notice').exists()).toBe(shown)
    if (shown) expect(find('visibility-conditions-notice').text()).toBe(DASHBOARD_RISK_NOTICE)
    expect(find('visibility-charts-notice').exists()).toBe(false)
  })

  it('names the charts that are not for everybody, and only counts those the user may not see', async () => {
    await mountNotice({ ...plain, charts: [limited(bar), open(table), hidden(kpi)] })
    expect(find('visibility-charts-notice').text()).toContain('仪表盘的可见范围不会自动开放内部图表的权限')
    expect(names()).toEqual([bar.name])
    expect(find('visibility-hidden-charts').text()).toBe('另有 1 张你无权查看的图表')
    expect(wrapper.text()).not.toContain(table.name)
    expect(wrapper.find('.el-alert__close-btn').exists()).toBe(false)
  })

  // The backend leaves out whether that chart filters the others (§6.1), so the text must not depend on anything else.
  it.each<[string, Partial<Dashboard>, boolean]>([
    ['no filters', {}, false],
    ['filters', { filters: salesDashboard.filters }, true],
  ])('%s and a chart the user may not see: there may be cross filters, also as the reason of a refusal', async (_name, more, known) => {
    await mountNotice({ ...plain, ...more, charts: [open(bar), open(table), hidden({ ...kpi, name: '机密' })] })
    const notice = find('visibility-hidden-conditions-notice')
    expect(notice.text()).toBe('仪表盘里有你无权查看的图表，可能还有你看不到的联动；可见范围内的用户也能按这些联动字段切分数据。')
    expect(notice.find('.el-alert__close-btn').exists()).toBe(false)
    expect(find('visibility-conditions-notice').exists()).toBe(known)
    expect(lastHint()).toEqual(['原因可能来自仪表盘里你无权查看的图表。需要扩大时，请联系管理员。'])
    expect(wrapper.text()).not.toContain('机密')
  })

  it('every chart can be seen: neither', async () => {
    await mountNotice({ ...plain, charts: [limited(bar), open(table)] })
    expect(find('visibility-hidden-conditions-notice').exists()).toBe(false)
    expect(lastHint()).toEqual([null])
  })

  it('the hidden chart was removed from the draft only: still said, the change applies to the saved dashboard', async () => {
    await mountNotice({ ...plain, charts: [open(bar), hidden(kpi)] }, { charts: [open(bar)], publishesConditions: false })
    expect(find('visibility-hidden-conditions-notice').exists()).toBe(true)
  })

  it('counts what is not saved yet as well, each chart once', async () => {
    await mountNotice({ ...plain, charts: [limited(bar)] }, { charts: [limited(bar), limited(table)], publishesConditions: true })
    expect(names()).toEqual([bar.name, table.name])
    expect(find('visibility-conditions-notice').exists()).toBe(true)
  })

  it('states both risks while it does not know yet: the change can be saved meanwhile', async () => {
    await mountNotice(null)
    expect(find('visibility-conditions-notice').exists()).toBe(true)
    expect(find('visibility-charts-notice').text()).toContain('正在读取')
    // So is the hint: the refusal may come first.
    expect(lastHint()).toEqual([expect.stringContaining('你无权查看的图表')])
  })

  it('a failed read keeps both, says so, and can be repeated', async () => {
    await mountNotice(new ApiError(500, { code: 'INTERNAL_ERROR', message: 'boom', requestId: 'r-1' }))
    expect(find('visibility-conditions-notice').exists()).toBe(true)
    expect(find('visibility-charts-notice').text()).toContain('没能读取仪表盘里有哪些受限的图表：boom')
    api.getDashboard.mockResolvedValueOnce({ ...plain, charts: [limited(bar)] })
    await find('visibility-charts-retry').trigger('click')
    await flushPromises()
    expect(names()).toEqual([bar.name])
    expect(find('visibility-conditions-notice').exists()).toBe(false)
  })
})
