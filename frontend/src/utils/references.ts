// Helpers for US-72 deletion reference protection (`RESOURCE_IN_USE`) and SQL dataset field
// reference protection (`DATASET_FIELD_IN_USE`), shared by the global ReferencesDialog and the
// resource delete entry points (架构 §3.3 step 8).
import type { ApiError } from '../api/errors'
import type {
  DatasetFieldInUseDetails,
  Id,
  ResourceInUseDetails,
  ResourceRef,
  ResourceType,
} from '../api/types'

export const RESOURCE_TYPE_LABELS: Readonly<Record<ResourceType, string>> = {
  DATASOURCE: '数据源',
  DATASET: '数据集',
  CHART: '图表',
  DASHBOARD: '仪表盘',
  REPORT: '报表',
}

export interface AffectedField {
  fieldId: Id
  columnName: string
}

export interface ReferencesAction {
  label: string
  type?: 'primary' | 'warning' | 'danger'
  run: () => void | Promise<void>
}

export interface ReferencesState {
  title: string
  /** Main explanation paragraph (e.g. `「订单」被 3 个图表、仪表盘筛选器或报表引用，不能删除。`). */
  summary: string
  /** Optional guidance paragraph below the list. */
  hint?: string
  /** Disappearing fields still referenced (`DATASET_FIELD_IN_USE`). */
  fields?: readonly AffectedField[]
  /** Up to 50 referencing resources; empty when backend fell back to foreign-key protection. */
  references: readonly ResourceRef[]
  /** Total number of references (`details.total`; 0 on FK fallback). */
  total: number
  /** Optional secondary action (e.g. "改为禁用" when deleting a user who owns resources). */
  action?: ReferencesAction
}

/** Route to open when clicking a reference item in ReferencesDialog (PRD US-72, 架构 §3.2). */
export function resourceRefPath(ref: Pick<ResourceRef, 'type' | 'id'>): string {
  switch (ref.type) {
    case 'DATASOURCE':
      return `/datasources/${ref.id}`
    case 'DATASET':
      return `/datasets/${ref.id}`
    case 'CHART':
      return `/charts/${ref.id}`
    case 'DASHBOARD':
      return `/dashboards/${ref.id}`
    case 'REPORT':
      return `/reports/${ref.id}`
  }
}

function isResourceType(value: unknown): value is ResourceType {
  return typeof value === 'string' && Object.hasOwn(RESOURCE_TYPE_LABELS, value)
}

function parseReferences(raw: unknown): ResourceRef[] {
  if (!Array.isArray(raw)) return []
  const out: ResourceRef[] = []
  for (const item of raw) {
    if (!item || typeof item !== 'object') continue
    const r = item as Partial<ResourceRef>
    if (isResourceType(r.type) && typeof r.id === 'number' && typeof r.name === 'string') {
      out.push({
        type: r.type,
        id: r.id,
        name: r.name,
        ownerId: typeof r.ownerId === 'number' ? r.ownerId : 0,
        ownerName: typeof r.ownerName === 'string' ? r.ownerName : '',
        accessible: typeof r.accessible === 'boolean' ? r.accessible : true,
      })
    }
  }
  return out
}

function parseFields(raw: unknown): AffectedField[] {
  if (!Array.isArray(raw)) return []
  const out: AffectedField[] = []
  for (const item of raw) {
    if (!item || typeof item !== 'object') continue
    const f = item as Partial<AffectedField>
    if (typeof f.fieldId === 'number' && typeof f.columnName === 'string') {
      out.push({ fieldId: f.fieldId, columnName: f.columnName })
    }
  }
  return out
}

/** Extracts `references` and `total` from a 409 `RESOURCE_IN_USE` error's `details`. */
export function extractResourceInUse(details: unknown): { references: ResourceRef[]; total: number } {
  const d = details as Partial<ResourceInUseDetails> | undefined
  const references = parseReferences(d?.references)
  const total = typeof d?.total === 'number' && Number.isFinite(d.total) && d.total >= 0 ? d.total : 0
  return { references, total }
}

/** Extracts `fields`, `references`, and `total` from a 422 `DATASET_FIELD_IN_USE` error's `details`. */
export function extractDatasetFieldInUse(details: unknown): {
  fields: AffectedField[]
  references: ResourceRef[]
  total: number
} {
  const d = details as Partial<DatasetFieldInUseDetails> | undefined
  const fields = parseFields(d?.fields)
  const references = parseReferences(d?.references)
  const total = typeof d?.total === 'number' && Number.isFinite(d.total) && d.total >= 0 ? d.total : 0
  return { fields, references, total }
}

/** Default dialog payload when `handleApiError` catches `RESOURCE_IN_USE` or `DATASET_FIELD_IN_USE`. */
export function referencesStateFromError(error: ApiError): ReferencesState {
  if (error.code === 'DATASET_FIELD_IN_USE') {
    const { fields, references, total } = extractDatasetFieldInUse(error.details)
    const count = Math.max(total, references.length)
    return {
      title: '字段正在被引用，无法保存',
      summary:
        count > 0
          ? `以下字段仍被 ${count} 个资源引用，不能移除。`
          : error.message || '部分字段仍被其他资源引用，不能移除。',
      hint: '请先调整或删除引用这些字段的图表、仪表盘筛选器或报表，再保存。',
      fields,
      references,
      total,
    }
  }

  const { references, total } = extractResourceInUse(error.details)
  const count = Math.max(total, references.length)
  return {
    title: '无法删除',
    summary:
      count > 0
        ? `该资源被 ${count} 个其他资源引用，不能删除。`
        : error.message || '该资源仍被其他资源引用，不能删除。',
    hint: '请先删除或调整引用它的资源，再删除它。',
    references,
    total,
  }
}
