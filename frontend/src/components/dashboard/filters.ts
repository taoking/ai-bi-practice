// Pure helpers and validation for dashboard global filters (PRD US-63, US-35; openapi.yaml
// `DashboardFilter`, `DashboardChartDataRequest`, `FilterValueInput`).
import { isApiError } from '../../api/errors'
import type {
  CellValue,
  DashboardChartSummary,
  DashboardFilter,
  DashboardFilterId,
  DashboardFilterType,
  DataType,
  FilterValueInput,
  Id,
} from '../../api/types'
import { checkName } from '../../views/datasources/validation'

export const DASHBOARD_MAX_FILTERS = 10
export const FILTER_ID_PATTERN = /^[A-Za-z0-9_-]{1,64}$/
export const FILTER_MAX_SELECT_VALUES = 1000
export const DATE_ONLY_PATTERN = /^\d{4}-\d{2}-\d{2}$/

export const SELECT_DATA_TYPES: readonly DataType[] = ['STRING', 'INTEGER', 'DECIMAL', 'BOOLEAN']
export const DATE_RANGE_DATA_TYPES: readonly DataType[] = ['DATE', 'DATETIME']

/** Generates a valid `DashboardFilterId` (`^[A-Za-z0-9_-]{1,64}$`) unique among `existingIds`. */
export function generateFilterId(existingIds: Iterable<string> = []): DashboardFilterId {
  const used = new Set(existingIds)
  for (let attempt = 0; attempt < 20; attempt += 1) {
    const candidate =
      typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function'
        ? `f_${crypto.randomUUID().replace(/-/g, '')}`
        : `f_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 10)}`
    if (FILTER_ID_PATTERN.test(candidate) && !used.has(candidate)) {
      return candidate
    }
  }
  let n = 1
  while (used.has(`filter_${n}`)) n += 1
  return `filter_${n}`
}

/** Whether `dataType` can be bound to a global filter of `filterType` (openapi.yaml `DashboardFilter`). */
export function isFieldCompatibleWithFilterType(
  dataType: DataType,
  filterType: DashboardFilterType,
): boolean {
  if (filterType === 'SELECT') return SELECT_DATA_TYPES.includes(dataType)
  return DATE_RANGE_DATA_TYPES.includes(dataType)
}

/** Default filter type for a dataset field's `dataType`, or `null` when unsupported (`UNKNOWN`). */
export function defaultFilterTypeForDataType(dataType: DataType): DashboardFilterType | null {
  if (DATE_RANGE_DATA_TYPES.includes(dataType)) return 'DATE_RANGE'
  if (SELECT_DATA_TYPES.includes(dataType)) return 'SELECT'
  return null
}

/** Whether `multiple = true` is allowed (`BOOLEAN` strictly forbids multi-select, openapi.yaml R8). */
export function canFilterBeMultiple(dataType: DataType, filterType: DashboardFilterType): boolean {
  return filterType === 'SELECT' && dataType !== 'BOOLEAN'
}

/** True when `filter` applies to `chart` (same dataset and not in `excludedChartIds`). */
export function filterAppliesToChart(
  filter: Pick<DashboardFilter, 'datasetId' | 'excludedChartIds'>,
  chart: Pick<DashboardChartSummary, 'id' | 'datasetId'>,
): boolean {
  if (filter.datasetId !== chart.datasetId) return false
  const excluded = filter.excludedChartIds ?? []
  return !excluded.includes(chart.id)
}

/** IDs of charts affected by `filter`. */
export function affectedChartIds(
  filter: Pick<DashboardFilter, 'datasetId' | 'excludedChartIds'>,
  charts: readonly Pick<DashboardChartSummary, 'id' | 'datasetId'>[],
): Id[] {
  return charts.filter((c) => filterAppliesToChart(filter, c)).map((c) => c.id)
}

/** Validates a calendar date string `YYYY-MM-DD`. */
export function isValidIsoDate(value: unknown): value is string {
  if (typeof value !== 'string' || !DATE_ONLY_PATTERN.test(value)) return false
  const [yStr, mStr, dStr] = value.split('-')
  const y = Number(yStr)
  const m = Number(mStr)
  const d = Number(dStr)
  const dt = new Date(Date.UTC(y, m - 1, d))
  return dt.getUTCFullYear() === y && dt.getUTCMonth() === m - 1 && dt.getUTCDate() === d
}

/** Normalizes raw filter values into contract-compliant `CellValue[]` (empty = no filter). */
export function normalizeFilterValues(
  filter: Pick<DashboardFilter, 'type' | 'multiple'>,
  rawValues: readonly CellValue[] | undefined,
): CellValue[] {
  if (!rawValues || rawValues.length === 0) return []
  if (filter.type === 'DATE_RANGE') {
    const start = isValidIsoDate(rawValues[0]) ? rawValues[0] : null
    const end = isValidIsoDate(rawValues[1]) ? rawValues[1] : null
    if (start === null && end === null) return []
    return [start, end]
  }
  const seen = new Set<CellValue>()
  const out: CellValue[] = []
  for (const v of rawValues) {
    if (v === null || v === undefined) continue
    if (seen.has(v)) continue
    seen.add(v)
    out.push(v)
    if (!filter.multiple) break
    if (out.length >= FILTER_MAX_SELECT_VALUES) break
  }
  return out
}

/** Checks whether two `CellValue[]` lists are equal element-by-element. */
export function areFilterValuesEqual(a: readonly CellValue[], b: readonly CellValue[]): boolean {
  if (a.length !== b.length) return false
  for (let i = 0; i < a.length; i += 1) {
    if (a[i] !== b[i]) return false
  }
  return true
}

/** Builds the initial runtime filter value map from each filter's `defaultValues` (US-63). */
export function initialFilterValueMap(
  filters: readonly DashboardFilter[],
): Map<DashboardFilterId, CellValue[]> {
  const map = new Map<DashboardFilterId, CellValue[]>()
  for (const filter of filters) {
    map.set(filter.id, normalizeFilterValues(filter, filter.defaultValues))
  }
  return map
}

/**
 * Reconciles current filter values against a newly loaded filter list (e.g. after save or
 * stale-filter reload): retains current values for filters whose type & multiple setting stayed
 * compatible, initializes new filters from `defaultValues`, and drops deleted filters.
 */
export function reconcileFilterValueMap(
  prevFilters: readonly DashboardFilter[],
  nextFilters: readonly DashboardFilter[],
  currentValues: ReadonlyMap<DashboardFilterId, CellValue[]>,
): Map<DashboardFilterId, CellValue[]> {
  const prevById = new Map(prevFilters.map((f) => [f.id, f]))
  const next = new Map<DashboardFilterId, CellValue[]>()
  for (const filter of nextFilters) {
    const prev = prevById.get(filter.id)
    const sameBinding =
      prev !== undefined &&
      prev.type === filter.type &&
      prev.datasetId === filter.datasetId &&
      prev.fieldId === filter.fieldId
    const values = sameBinding ? currentValues.get(filter.id) : undefined
    next.set(filter.id, normalizeFilterValues(filter, values ?? filter.defaultValues))
  }
  return next
}

/**
 * Every filter that currently has a usable value, normalized, whichever charts it applies to:
 * the payload for `POST /api/dashboards/{id}/charts/{chartId}/sql` (架构 §3.4, US-94).
 */
export function activeFilterValues(
  filters: readonly DashboardFilter[],
  valuesByFilterId: ReadonlyMap<DashboardFilterId, CellValue[]>,
): FilterValueInput[] {
  const out: FilterValueInput[] = []
  for (const filter of filters) {
    const normalized = normalizeFilterValues(filter, valuesByFilterId.get(filter.id))
    if (normalized.length === 0) continue
    if (
      filter.type === 'DATE_RANGE' &&
      typeof normalized[0] === 'string' &&
      typeof normalized[1] === 'string' &&
      normalized[0] > normalized[1]
    ) {
      continue
    }
    out.push({ filterId: filter.id, values: normalized })
  }
  return out
}

/**
 * Builds the `FilterValueInput[]` payload for `POST /api/dashboards/{id}/charts/{chartId}/data`:
 * includes only active (non-empty) filters that apply to `chart`.
 */
export function chartFilterValuesForChart(
  filters: readonly DashboardFilter[],
  valuesByFilterId: ReadonlyMap<DashboardFilterId, CellValue[]>,
  chart: Pick<DashboardChartSummary, 'id' | 'datasetId'>,
): FilterValueInput[] {
  return activeFilterValues(
    filters.filter((filter) => filterAppliesToChart(filter, chart)),
    valuesByFilterId,
  )
}

/**
 * Removes any `excludedChartIds` not present in `layoutChartIds` (openapi.yaml requires every
 * excluded chart ID to exist in `layout`).
 */
export function pruneExcludedChartIds(
  filters: readonly DashboardFilter[],
  layoutChartIds: ReadonlySet<Id>,
): DashboardFilter[] {
  return filters.map((filter) => {
    const excluded = (filter.excludedChartIds ?? []).filter((id) => layoutChartIds.has(id))
    return {
      ...filter,
      multiple: filter.type === 'SELECT' ? Boolean(filter.multiple) : false,
      excludedChartIds: Array.from(new Set(excluded)),
      defaultValues: normalizeFilterValues(filter, filter.defaultValues),
    }
  })
}

/** Deep-clones a filter list so draft edits never mutate persisted dashboard state. */
export function cloneFilters(filters: readonly DashboardFilter[]): DashboardFilter[] {
  return filters.map((f) => ({
    id: f.id,
    name: f.name,
    type: f.type,
    multiple: f.type === 'SELECT' ? Boolean(f.multiple) : false,
    datasetId: f.datasetId,
    fieldId: f.fieldId,
    excludedChartIds: [...(f.excludedChartIds ?? [])],
    defaultValues: [...(f.defaultValues ?? [])],
  }))
}

/** Deep equality check on two filter configurations for dirty-state tracking. */
export function areFiltersEqual(a: readonly DashboardFilter[], b: readonly DashboardFilter[]): boolean {
  if (a.length !== b.length) return false
  for (let i = 0; i < a.length; i += 1) {
    const left = a[i]
    const right = b[i]
    if (
      left.id !== right.id ||
      left.name !== right.name ||
      left.type !== right.type ||
      Boolean(left.multiple) !== Boolean(right.multiple) ||
      left.datasetId !== right.datasetId ||
      left.fieldId !== right.fieldId
    ) {
      return false
    }
    const leftExcl = left.excludedChartIds ?? []
    const rightExcl = right.excludedChartIds ?? []
    if (leftExcl.length !== rightExcl.length || leftExcl.some((v, idx) => v !== rightExcl[idx])) {
      return false
    }
    if (!areFilterValuesEqual(left.defaultValues ?? [], right.defaultValues ?? [])) {
      return false
    }
  }
  return true
}

/** Formats a scalar filter value for display (booleans as "是" / "否"). */
export function formatFilterOptionLabel(value: CellValue): string {
  if (typeof value === 'boolean') return value ? '是' : '否'
  if (value === null || value === undefined) return ''
  if (value === '') return '（空字符串）'
  if (typeof value === 'string' && value.trim() !== value) return `“${value}”`
  return String(value)
}

/** Parses a manually entered string value for a SELECT filter according to field `dataType`. */
export function parseSelectValueForType(raw: string, dataType: DataType): CellValue | null {
  if (dataType === 'STRING') return raw
  const trimmed = raw.trim()
  if (trimmed === '') return null
  if (dataType === 'INTEGER') {
    if (!/^-?\d+$/.test(trimmed)) return null
    const n = Number(trimmed)
    return Number.isSafeInteger(n) ? n : null
  }
  if (dataType === 'DECIMAL') {
    if (!/^-?\d+(\.\d+)?$/.test(trimmed)) return null
    const n = Number(trimmed)
    return Number.isFinite(n) ? n : null
  }
  if (dataType === 'BOOLEAN') {
    if (trimmed === 'true' || trimmed === '是') return true
    if (trimmed === 'false' || trimmed === '否') return false
    return null
  }
  return null
}

/** Checks whether a single `defaultValues` item matches `dataType` for a `SELECT` filter. */
export function isSelectValueValidForType(value: CellValue, dataType: DataType): boolean {
  if (value === null) return false
  if (dataType === 'STRING') return typeof value === 'string'
  if (dataType === 'INTEGER') return typeof value === 'number' && Number.isSafeInteger(value)
  if (dataType === 'DECIMAL') return typeof value === 'number' && Number.isFinite(value)
  if (dataType === 'BOOLEAN') return typeof value === 'boolean'
  return false
}

export interface FilterValidationContext {
  existingIds?: ReadonlySet<string>
  fieldDataType?: DataType
  layoutChartIds?: ReadonlySet<Id>
}

/** Validates one `DashboardFilter` against openapi.yaml rules. Returns error messages (empty = valid). */
export function validateDashboardFilter(
  filter: DashboardFilter,
  ctx: FilterValidationContext = {},
): string[] {
  const errors: string[] = []
  if (!FILTER_ID_PATTERN.test(filter.id)) {
    errors.push('筛选器 ID 格式不合法（仅允许 1～64 位字母、数字、_、-）')
  } else if (ctx.existingIds?.has(filter.id)) {
    errors.push('筛选器 ID 在仪表盘内重复')
  }

  const nameErr = checkName(filter.name)
  if (nameErr) errors.push(nameErr)

  if (!Number.isInteger(filter.datasetId) || filter.datasetId < 1) {
    errors.push('请选择数据集')
  }
  if (!Number.isInteger(filter.fieldId) || filter.fieldId < 1) {
    errors.push('请选择字段')
  }

  if (ctx.fieldDataType) {
    if (!isFieldCompatibleWithFilterType(ctx.fieldDataType, filter.type)) {
      errors.push(
        filter.type === 'SELECT'
          ? '下拉筛选器仅支持字符串、数值或布尔字段'
          : '日期范围筛选器仅支持日期或日期时间字段',
      )
    }
    if (ctx.fieldDataType === 'BOOLEAN' && filter.multiple) {
      errors.push('布尔字段不支持多选')
    }
  }

  const defaults = filter.defaultValues ?? []
  if (filter.type === 'DATE_RANGE') {
    if (defaults.length !== 0) {
      if (defaults.length !== 2) {
        errors.push('日期范围默认值需包含开始和结束两个日期')
      } else {
        const [start, end] = defaults
        const startOk = start === null || isValidIsoDate(start)
        const endOk = end === null || isValidIsoDate(end)
        if (!startOk || !endOk) {
          errors.push('日期范围默认值格式必须为 YYYY-MM-DD')
        } else if (start === null && end === null) {
          errors.push('日期范围默认值不能两端同时为空')
        } else if (typeof start === 'string' && typeof end === 'string' && start > end) {
          errors.push('开始日期不能晚于结束日期')
        }
      }
    }
  } else {
    if (!filter.multiple && defaults.length > 1) {
      errors.push('单选筛选器最多只能设置 1 个默认值')
    }
    if (defaults.length > FILTER_MAX_SELECT_VALUES) {
      errors.push(`默认值最多设置 ${FILTER_MAX_SELECT_VALUES} 个`)
    }
    if (ctx.fieldDataType && defaults.some((v) => !isSelectValueValidForType(v, ctx.fieldDataType!))) {
      errors.push('默认值类型与所选字段不匹配')
    }
  }

  if (ctx.layoutChartIds) {
    const invalidExcluded = (filter.excludedChartIds ?? []).filter((id) => !ctx.layoutChartIds!.has(id))
    if (invalidExcluded.length > 0) {
      errors.push('排除的图表不在当前仪表盘布局中')
    }
  }

  return errors
}

/**
 * True when an error from `POST /api/dashboards/{id}/charts/{chartId}/data` indicates that
 * a submitted `filterId` no longer belongs to this dashboard (400 `VALIDATION_FAILED` on
 * `filterValues[i].filterId` with `NOT_FOUND`, openapi.yaml `DashboardChartDataRequest`).
 */
export function isStaleFilterIdError(err: unknown): boolean {
  if (!isApiError(err) || err.status !== 400 || err.code !== 'VALIDATION_FAILED') return false
  return err.fieldErrors.some(
    (fe) => /^filterValues\[\d+\]\.filterId$/.test(fe.field) && (!fe.code || fe.code === 'NOT_FOUND'),
  )
}
