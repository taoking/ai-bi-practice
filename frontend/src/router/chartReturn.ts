import type { Router } from 'vue-router'

interface ChartReturn {
  token: string
  dashboardId: number
  chartId: number
}

let pending: ChartReturn | undefined

// Vue Router commits history.state before mounting the destination. Only the
// matching navigation can claim the in-memory IDs, even if another route wins.
export async function returnWithChart(router: Router, dashboardId: number, chartId: number) {
  const token = crypto.getRandomValues(new Uint32Array(4)).join('-')
  pending = { token, dashboardId, chartId }
  try {
    await router.replace({
      path: `/dashboards/${dashboardId}`,
      query: { mode: 'edit' },
      state: { chartReturn: token },
    })
  } finally {
    if (pending?.token === token) pending = undefined
  }
}

export function takeReturnedChart(dashboardId: number): number | undefined {
  if (!pending || history.state?.chartReturn !== pending.token) return
  const intent = pending
  pending = undefined
  if (intent.dashboardId === dashboardId) return intent.chartId
}
