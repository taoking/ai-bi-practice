import { describe, expect, it } from 'vitest'
import { ApiError } from '../../api/errors'
import {
  extractDatasetFieldInUse,
  extractResourceInUse,
  referencesStateFromError,
  RESOURCE_TYPE_LABELS,
  resourceRefPath,
} from '../references'

describe('references helpers (US-72)', () => {
  it('maps each ResourceType to its label and detail/view route', () => {
    expect(RESOURCE_TYPE_LABELS).toEqual({
      DATASOURCE: '数据源',
      DATASET: '数据集',
      CHART: '图表',
      DASHBOARD: '仪表盘',
      REPORT: '报表',
    })
    expect(resourceRefPath({ type: 'DATASOURCE', id: 1 })).toBe('/datasources/1')
    expect(resourceRefPath({ type: 'DATASET', id: 2 })).toBe('/datasets/2')
    expect(resourceRefPath({ type: 'CHART', id: 3 })).toBe('/charts/3')
    expect(resourceRefPath({ type: 'DASHBOARD', id: 4 })).toBe('/dashboards/4')
    expect(resourceRefPath({ type: 'REPORT', id: 5 })).toBe('/reports/5')
  })

  it('extractResourceInUse parses valid details and tolerates missing/FK fallback details', () => {
    expect(
      extractResourceInUse({
        total: 2,
        references: [
          { type: 'CHART', id: 7, name: '销售额', ownerId: 2, ownerName: '编辑者', accessible: true },
          { type: 'REPORT', id: 9, name: '（无权查看的报表）', ownerId: 3, ownerName: '另一位编辑者', accessible: false },
        ],
      }),
    ).toEqual({
      total: 2,
      references: [
        { type: 'CHART', id: 7, name: '销售额', ownerId: 2, ownerName: '编辑者', accessible: true },
        { type: 'REPORT', id: 9, name: '（无权查看的报表）', ownerId: 3, ownerName: '另一位编辑者', accessible: false },
      ],
    })
    // Missing accessible defaults to true for backward compatibility.
    expect(
      extractResourceInUse({
        total: 1,
        references: [{ type: 'CHART', id: 7, name: '销售额', ownerId: 2, ownerName: '编辑者' }],
      }),
    ).toEqual({
      total: 1,
      references: [{ type: 'CHART', id: 7, name: '销售额', ownerId: 2, ownerName: '编辑者', accessible: true }],
    })
    expect(extractResourceInUse({ total: 0 })).toEqual({ total: 0, references: [] })
    expect(extractResourceInUse(undefined)).toEqual({ total: 0, references: [] })
  })

  it('keeps references of every known type and drops unknown ones', () => {
    const ref = { id: 1, name: 'n', ownerId: 2, ownerName: '编辑者', accessible: true }
    const known = Object.keys(RESOURCE_TYPE_LABELS).map((type) => ({ ...ref, type }))
    const unknown = ['WIDGET', 'constructor', 1, null].map((type) => ({ ...ref, type }))
    expect(extractResourceInUse({ total: 9, references: [...known, ...unknown] })).toEqual({
      total: 9,
      references: known,
    })
  })

  it('extractDatasetFieldInUse parses affected fields and references', () => {
    expect(
      extractDatasetFieldInUse({
        fields: [{ fieldId: 101, columnName: 'region' }],
        references: [{ type: 'DASHBOARD', id: 5, name: '经营看板', ownerId: 1, ownerName: '管理员', accessible: true }],
        total: 1,
      }),
    ).toEqual({
      fields: [{ fieldId: 101, columnName: 'region' }],
      references: [{ type: 'DASHBOARD', id: 5, name: '经营看板', ownerId: 1, ownerName: '管理员', accessible: true }],
      total: 1,
    })
  })

  it('referencesStateFromError formats both RESOURCE_IN_USE and DATASET_FIELD_IN_USE', () => {
    const inUse = referencesStateFromError(
      new ApiError(409, {
        code: 'RESOURCE_IN_USE',
        message: '被引用',
        details: {
          total: 1,
          references: [{ type: 'DATASET', id: 11, name: '订单', ownerId: 2, ownerName: '编辑者', accessible: true }],
        },
      }),
    )
    expect(inUse.title).toBe('无法删除')
    expect(inUse.total).toBe(1)
    expect(inUse.references).toHaveLength(1)

    const fieldInUse = referencesStateFromError(
      new ApiError(422, {
        code: 'DATASET_FIELD_IN_USE',
        message: '字段被引用',
        details: {
          fields: [{ fieldId: 101, columnName: 'region' }],
          references: [{ type: 'CHART', id: 7, name: '区域分布', ownerId: 2, ownerName: '编辑者', accessible: true }],
          total: 1,
        },
      }),
    )
    expect(fieldInUse.title).toBe('字段正在被引用，无法保存')
    expect(fieldInUse.hint).toBe('请先调整或删除引用这些字段的图表、仪表盘筛选器或报表，再保存。')
    expect(fieldInUse.fields).toEqual([{ fieldId: 101, columnName: 'region' }])
    expect(fieldInUse.references).toHaveLength(1)
  })
})
