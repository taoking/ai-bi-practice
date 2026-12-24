import { describe, expect, it } from 'vitest'
import { orderDateFilter, regionFilter, salesDashboard } from '../../../test/fixtures/dashboards'
import { locateSaveErrors } from '../saveErrors'

const sent = { layout: salesDashboard.layout, filters: [regionFilter, orderDateFilter] }
const locate = (errors: Record<string, string>) =>
  locateSaveErrors(errors, sent, (id) => salesDashboard.charts.find((c) => c.id === id)?.name ?? `#${id}`)

describe('locateSaveErrors (US-95)', () => {
  it.each([
    ['filters[1].fieldId', '第 2 个筛选器「下单日期」：x'],
    ['filters[0].excludedChartIds', '第 1 个筛选器「区域」：x'],
    ['filters[0].excludedChartIds[2]', '第 1 个筛选器「区域」：x'],
    ['layout[1].crossFilter.fields', '第 2 张图表「订单明细表」的联动：x'],
    ['layout[0].crossFilter.excludedChartIds', '第 1 张图表「各区域销售额」的联动：x'],
    ['layout[2].chartId', '第 3 张图表「客户总数」：x'],
  ])('%s', (path, text) => {
    expect(locate({ [path]: 'x' })).toEqual({ located: [text], rest: {} })
  })

  it('keeps the order, and leaves the errors about anything else to the form', () => {
    expect(locate({ 'layout[1].crossFilter.fields': 'a', name: 'b', 'filters[0].fieldId': 'c', filters: 'd', 'filters[7].name': 'e' })).toEqual({
      located: ['第 2 张图表「订单明细表」的联动：a', '第 1 个筛选器「区域」：c'],
      rest: { name: 'b', filters: 'd', 'filters[7].name': 'e' },
    })
  })
})
