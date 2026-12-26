// Numbers written into a template (fixed filter values, fixed parameter defaults) (#565). Text that cannot be
// turned into a number without changing its value stays in the draft as text, is pointed out at the control, and
// keeps the draft from being sent. Integers beyond the safe range are refused as well: after loading them again
// nobody can tell whether they were rounded, so such a template opens read-only (compatibility.ts).
import type { ReportTemplate, ScalarValue } from '../api/types'
import { parseScalarInput } from '../components/editor/filterState'
import { inexactNumberMessage, isNumericLiteral, isUnsafeInteger, parseExactNumber } from '../utils/exactNumber'
import { effectiveValueType, parametersOf } from './parameterOps'
import type { DatasetFieldsLookup } from './templateOps'

/** `parseScalarInput` that keeps a number as typed when it cannot be stored exactly. */
export const parseStoredScalar: typeof parseScalarInput = (raw, dataType) => {
  if ((dataType === 'INTEGER' || dataType === 'DECIMAL') && isNumericLiteral(raw)) {
    const n = parseExactNumber(raw)
    return n === null || isUnsafeInteger(n) ? raw.trim() : n
  }
  return parseScalarInput(raw, dataType)
}

/** Message for the first value of a numeric field or parameter that cannot be stored exactly. */
export function storedNumberError(values: readonly unknown[], dataType: string | undefined): string | null {
  if (dataType !== 'INTEGER' && dataType !== 'DECIMAL') return null
  const bad = values.find((v) => isUnsafeInteger(v) || (typeof v === 'string' && isInexactText(v)))
  return bad === undefined ? null : inexactNumberMessage(bad)
}

function isInexactText(raw: string): boolean {
  if (!isNumericLiteral(raw)) return false // not a number at all: another error
  const n = parseExactNumber(raw)
  return n === null || isUnsafeInteger(n)
}

/** Why the draft must not be sent yet, naming the place; `null` when all its numbers are exact. */
export function templateNumberError(template: ReportTemplate, fieldsLookup: DatasetFieldsLookup): string | null {
  for (const param of parametersOf(template)) {
    if (param.defaultValue?.mode !== 'FIXED') continue
    const err = storedNumberError([param.defaultValue.value].flat(), effectiveValueType(param, fieldsLookup))
    if (err) return `参数「${param.name}」的默认值${err}`
  }
  for (const source of template.sources) {
    for (const filter of source.filters ?? []) {
      const field = fieldsLookup(source.datasetId)?.find((f) => f.id === filter.fieldId)
      const err = storedNumberError((filter.values ?? []) as readonly ScalarValue[], field?.dataType)
      if (err) return `来源「${source.name}」中「${field?.displayName ?? filter.fieldId}」的筛选值${err}`
    }
  }
  return null
}
