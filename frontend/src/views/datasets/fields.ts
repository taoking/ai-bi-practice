// Field metadata editing on the dataset detail page (PRD US-31; openapi.yaml `DatasetFieldUpdate`).
// Pure functions, so the rules are unit tested without the page. The backend checks again; its
// `fieldErrors` (`fields[i].displayName`, ...) win (PRD §2.12).
import type { Aggregation, DataType, DatasetField, DatasetFieldUpdate, FieldRole } from '../../api/types'
import { AGGREGATIONS_BY_TYPE } from '../../spec/rules'
import { charCount, DESCRIPTION_MAX, NAME_MAX } from '../datasources/validation'

export const ROLE_LABELS: Record<FieldRole, string> = {
  DIMENSION: '维度',
  MEASURE: '度量',
}

/** Display name: same rule as `Name` (trimmed 1～64). */
export const DISPLAY_NAME_MAX = NAME_MAX
export { DESCRIPTION_MAX }

/** Editable part of a field; `description` is '' when empty. */
export interface FieldDraft {
  id: number
  displayName: string
  role: FieldRole
  defaultAggregation: Aggregation | null
  hidden: boolean
  description: string
}

/** Aggregations a field of this type may default to (US-40, openapi `Aggregation`). */
export function aggregationsFor(dataType: DataType): readonly Aggregation[] {
  return AGGREGATIONS_BY_TYPE[dataType]
}

/** `UNKNOWN` fields can only be dimensions (no aggregation applies to them). */
export function rolesFor(dataType: DataType): readonly FieldRole[] {
  return aggregationsFor(dataType).length > 0 ? ['DIMENSION', 'MEASURE'] : ['DIMENSION']
}

/**
 * Aggregation picked when a field becomes a measure: `SUM` for numbers (the US-30 default),
 * `COUNT` for other types; null when none applies.
 */
export function defaultAggregationFor(dataType: DataType): Aggregation | null {
  const allowed = aggregationsFor(dataType)
  if (allowed.includes('SUM')) return 'SUM'
  if (allowed.includes('COUNT')) return 'COUNT'
  return allowed[0] ?? null
}

export function toDraft(field: DatasetField): FieldDraft {
  return {
    id: field.id,
    displayName: field.displayName,
    role: field.role,
    defaultAggregation: field.role === 'MEASURE' ? (field.defaultAggregation ?? null) : null,
    hidden: field.hidden,
    description: field.description ?? '',
  }
}

/** Role change: a measure gets an aggregation the type allows, a dimension none (openapi). */
export function withRole(draft: FieldDraft, dataType: DataType, role: FieldRole): FieldDraft {
  if (role === 'DIMENSION') return { ...draft, role, defaultAggregation: null }
  const keep = draft.defaultAggregation !== null && aggregationsFor(dataType).includes(draft.defaultAggregation)
  return { ...draft, role, defaultAggregation: keep ? draft.defaultAggregation : defaultAggregationFor(dataType) }
}

/** Request item: display name trimmed (the backend stores it trimmed), empty description = null. */
export function toUpdate(draft: FieldDraft): DatasetFieldUpdate {
  const description = draft.description.trim()
  return {
    id: draft.id,
    displayName: draft.displayName.trim(),
    role: draft.role,
    defaultAggregation: draft.role === 'MEASURE' ? draft.defaultAggregation : null,
    hidden: draft.hidden,
    description: description === '' ? null : description,
  }
}

/** Whether the draft differs from the stored field, as it would be saved. */
export function fieldChanged(field: DatasetField, draft: FieldDraft): boolean {
  const saved = toUpdate(toDraft(field))
  const next = toUpdate(draft)
  return (
    saved.displayName !== next.displayName ||
    saved.role !== next.role ||
    saved.defaultAggregation !== next.defaultAggregation ||
    saved.hidden !== next.hidden ||
    saved.description !== next.description
  )
}

export function checkDisplayName(value: string): string | null {
  const trimmed = value.trim()
  if (trimmed === '') return '请输入显示名'
  if (charCount(trimmed) > DISPLAY_NAME_MAX) return `显示名不超过 ${DISPLAY_NAME_MAX} 个字符`
  return null
}

export function checkFieldDescription(value: string): string | null {
  if (charCount(value.trim()) > DESCRIPTION_MAX) return `描述不超过 ${DESCRIPTION_MAX} 个字符`
  return null
}

/** A measure needs an aggregation its type allows (openapi `DatasetFieldUpdate.defaultAggregation`). */
export function checkAggregation(draft: FieldDraft, dataType: DataType): string | null {
  if (draft.role !== 'MEASURE') return null
  if (draft.defaultAggregation === null) return '请选择默认聚合'
  if (!aggregationsFor(dataType).includes(draft.defaultAggregation)) return '这个类型不能用该聚合'
  return null
}

/** Paths of the field errors the table shows, as the backend names them (`fields[3].displayName`). */
export type FieldPath = `fields[${number}].${'displayName' | 'role' | 'defaultAggregation' | 'description'}`

export const FIELD_PATH = /^fields\[\d+\]\.(displayName|role|defaultAggregation|description)$/

export const fieldPath = (index: number, key: 'displayName' | 'role' | 'defaultAggregation' | 'description'): FieldPath =>
  `fields[${index}].${key}`

/** Front-end errors of all drafts, keyed like the backend's fieldErrors. */
export function draftErrors(fields: readonly DatasetField[], drafts: readonly FieldDraft[]): Partial<Record<FieldPath, string>> {
  const errors: Partial<Record<FieldPath, string>> = {}
  drafts.forEach((d, i) => {
    const type = fields[i]?.dataType ?? 'UNKNOWN'
    const name = checkDisplayName(d.displayName)
    if (name) errors[fieldPath(i, 'displayName')] = name
    const agg = checkAggregation(d, type)
    if (agg) errors[fieldPath(i, 'defaultAggregation')] = agg
    const desc = checkFieldDescription(d.description)
    if (desc) errors[fieldPath(i, 'description')] = desc
  })
  return errors
}
