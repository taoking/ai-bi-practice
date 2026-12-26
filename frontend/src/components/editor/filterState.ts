// Pure helpers for chart-level filter editing (PRD US-40, US-52, openapi.yaml `Filter`).
// Value parsing and formatting stay here so FilterControl.vue stays thin and unit-tested.
import type { DataType, Filter, FilterOperator, ScalarValue } from '../../api/types'

export type FilterValueKind = 'none' | 'single' | 'between' | 'list'

const DATE_ONLY_RE = /^\d{4}-\d{2}-\d{2}$/

/** How many values `operator` takes, as UI control shapes (R9). */
export function filterValueKind(operator: FilterOperator): FilterValueKind {
  switch (operator) {
    case 'IS_NULL':
    case 'IS_NOT_NULL':
      return 'none'
    case 'BETWEEN':
      return 'between'
    case 'IN':
    case 'NOT_IN':
      return 'list'
    default:
      return 'single'
  }
}

/** True when a scalar value is a `YYYY-MM-DD` date string (without time). */
export function isDateOnlyValue(value: ScalarValue | undefined): boolean {
  return typeof value === 'string' && DATE_ONLY_RE.test(value)
}

/**
 * Parses one text input into a typed `ScalarValue` for `dataType`, or `null` when empty.
 * Invalid numeric text is returned as-is (string) so contract validation (R10) surfaces the
 * type-mismatch error and blocks preview / save instead of silently dropping the input.
 */
export function parseScalarInput(raw: string, dataType: DataType): ScalarValue | null {
  if (dataType === 'STRING') return raw === '' ? null : raw
  const trimmed = raw.trim()
  if (trimmed === '') return null
  if (dataType === 'INTEGER' || dataType === 'DECIMAL') {
    const n = Number(trimmed)
    return Number.isFinite(n) ? n : trimmed
  }
  if (dataType === 'BOOLEAN') {
    if (trimmed === 'true') return true
    if (trimmed === 'false') return false
    return trimmed
  }
  if (dataType === 'DATE' || dataType === 'DATETIME') return trimmed
  return null
}

/**
 * Splits a comma-separated manual list (`IN` / `NOT_IN`, US-52) on ASCII `,` or Chinese `，` into
 * typed values; blank segments are dropped.
 */
export function parseListInput(raw: string, dataType: DataType, parse = parseScalarInput): ScalarValue[] {
  const parts = raw
    .split(/[,，]/)
    .map((s) => s.trim())
    .filter((s) => s.length > 0)
  if (dataType === 'STRING') return parts
  return parts
    .map((part) => parse(part, dataType))
    .filter((v): v is ScalarValue => v !== null)
}

/** Formats list values back into a comma-separated string for the text input. */
export function formatListValues(values: readonly ScalarValue[] | undefined): string {
  return (values ?? []).map((v) => String(v)).join(', ')
}

/** Formats a single scalar value for text / date inputs (`''` when absent). */
export function formatScalarValue(value: ScalarValue | undefined): string {
  return value === undefined ? '' : String(value)
}

/** Builds the `values` array from a `BETWEEN` pair of text inputs. */
export function parseBetweenInputs(
  startRaw: string,
  endRaw: string,
  dataType: DataType,
  parse = parseScalarInput,
): ScalarValue[] {
  const start = parse(startRaw, dataType)
  const end = parse(endRaw, dataType)
  const out: ScalarValue[] = []
  if (start !== null) out.push(start)
  if (end !== null) out.push(end)
  return out
}

/** Returns `filter` with a new `operator`, keeping as many existing values as the new shape takes. */
export function withFilterOperator(filter: Filter, operator: FilterOperator): Filter {
  if (filter.operator === operator) return filter
  const prev = filter.values ?? []
  const kind = filterValueKind(operator)
  const values =
    kind === 'none'
      ? []
      : kind === 'single'
        ? prev.slice(0, 1)
        : kind === 'between'
          ? prev.slice(0, 2)
          : [...prev]
  return { fieldId: filter.fieldId, operator, values }
}

/** Returns `filter` with `values` replaced. */
export function withFilterValues(filter: Filter, values: ScalarValue[]): Filter {
  return { ...filter, values }
}
