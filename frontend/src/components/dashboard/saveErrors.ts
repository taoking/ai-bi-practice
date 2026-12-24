// Says which filter or chart a refused dashboard save is about (PRD US-95, 架构 §3.6; openapi.yaml
// `DashboardWriteFields`): the backend answers with paths like `filters[1].fieldId`.
import type { DashboardFilter, DashboardLayoutItem, Id } from '../../api/types'

export interface LocatedSaveErrors {
  /** "第 2 个筛选器「区域」：…", in the order of the answer. */
  located: string[]
  /** Errors about anything else, still keyed by path. */
  rest: Record<string, string>
}

/**
 * `errors` are keyed by field path (see `fieldErrorMap`); `sent` is the request they answer. Goes by the
 * path alone, never by the error code, as the contract asks.
 */
export function locateSaveErrors(
  errors: Readonly<Record<string, string>>,
  sent: { layout: readonly DashboardLayoutItem[]; filters: readonly DashboardFilter[] },
  chartName: (chartId: Id) => string,
): LocatedSaveErrors {
  const out: LocatedSaveErrors = { located: [], rest: {} }
  for (const [path, message] of Object.entries(errors)) {
    const match = /^(filters|layout)\[(\d+)\](\.crossFilter\b)?/.exec(path)
    const index = Number(match?.[2])
    const filter = match?.[1] === 'filters' ? sent.filters[index] : undefined
    const item = match?.[1] === 'layout' ? sent.layout[index] : undefined
    if (filter) {
      out.located.push(`第 ${index + 1} 个筛选器「${filter.name}」：${message}`)
    } else if (item) {
      const what = match?.[3] ? '的联动' : ''
      out.located.push(`第 ${index + 1} 张图表「${chartName(item.chartId)}」${what}：${message}`)
    } else {
      out.rest[path] = message
    }
  }
  return out
}
