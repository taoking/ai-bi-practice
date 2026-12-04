// Field metadata rules (US-31): roles and aggregations by type, request mapping, checks.
import { describe, expect, it } from 'vitest'
import type { DataType, DatasetField } from '../../../api/types'
import { ordersDataset, productsDataset } from '../../../test/fixtures/datasets'
import {
  aggregationsFor,
  checkAggregation,
  checkDisplayName,
  checkFieldDescription,
  defaultAggregationFor,
  draftErrors,
  FIELD_PATH,
  fieldChanged,
  rolesFor,
  toDraft,
  toUpdate,
  withRole,
} from '../fields'

const field = (id: number): DatasetField => {
  const f = [...ordersDataset.fields, ...productsDataset.fields].find((x) => x.id === id)
  if (!f) throw new Error(`no field ${id}`)
  return f
}
const AMOUNT = field(104) // DECIMAL, MEASURE + SUM
const REGION = field(101) // STRING, DIMENSION
const ORDER_DATE = field(102) // DATE
const PAYLOAD = field(107) // UNKNOWN, hidden

describe('roles and aggregations by type', () => {
  it.each<[DataType, string[]]>([
    ['INTEGER', ['SUM', 'AVG', 'MIN', 'MAX', 'COUNT', 'COUNT_DISTINCT']],
    ['DECIMAL', ['SUM', 'AVG', 'MIN', 'MAX', 'COUNT', 'COUNT_DISTINCT']],
    ['DATE', ['MIN', 'MAX', 'COUNT', 'COUNT_DISTINCT']],
    ['DATETIME', ['MIN', 'MAX', 'COUNT', 'COUNT_DISTINCT']],
    ['STRING', ['COUNT', 'COUNT_DISTINCT']],
    ['BOOLEAN', ['COUNT', 'COUNT_DISTINCT']],
    ['UNKNOWN', []],
  ])('%s allows %j', (type, expected) => {
    expect(aggregationsFor(type)).toEqual(expected)
  })

  it('UNKNOWN fields can only be dimensions', () => {
    expect(rolesFor('UNKNOWN')).toEqual(['DIMENSION'])
    expect(rolesFor('STRING')).toEqual(['DIMENSION', 'MEASURE'])
  })

  it('default aggregation of a new measure: SUM for numbers, COUNT otherwise, none for UNKNOWN', () => {
    expect(defaultAggregationFor('INTEGER')).toBe('SUM')
    expect(defaultAggregationFor('DECIMAL')).toBe('SUM')
    expect(defaultAggregationFor('DATE')).toBe('COUNT')
    expect(defaultAggregationFor('STRING')).toBe('COUNT')
    expect(defaultAggregationFor('UNKNOWN')).toBeNull()
  })
})

describe('drafts', () => {
  it('toDraft / toUpdate round trip keeps a field as stored', () => {
    const fields: DatasetField[] = ordersDataset.fields
    for (const f of fields) {
      expect(toUpdate(toDraft(f))).toEqual({
        id: f.id,
        displayName: f.displayName,
        role: f.role,
        defaultAggregation: f.defaultAggregation ?? null,
        hidden: f.hidden,
        description: f.description ?? null,
      })
      expect(fieldChanged(f, toDraft(f))).toBe(false)
    }
  })

  it('toUpdate trims the display name and sends an empty description as null', () => {
    const d = { ...toDraft(REGION), displayName: '  大区 ', description: '   ' }
    expect(toUpdate(d)).toMatchObject({ displayName: '大区', description: null })
    expect(toUpdate({ ...d, description: ' 按销售大区 ' }).description).toBe('按销售大区')
  })

  it('a change that only adds spaces is no change', () => {
    expect(fieldChanged(REGION, { ...toDraft(REGION), displayName: ` ${REGION.displayName} ` })).toBe(false)
    expect(fieldChanged(REGION, { ...toDraft(REGION), hidden: true })).toBe(true)
  })

  it('dimension → measure picks an allowed aggregation; measure → dimension clears it', () => {
    const measure = withRole(toDraft(ORDER_DATE), 'DATE', 'MEASURE')
    expect(measure).toMatchObject({ role: 'MEASURE', defaultAggregation: 'COUNT' })
    expect(withRole(toDraft(AMOUNT), 'DECIMAL', 'DIMENSION')).toMatchObject({ role: 'DIMENSION', defaultAggregation: null })
    // An allowed aggregation already picked is kept.
    const avg = { ...toDraft(AMOUNT), defaultAggregation: 'AVG' as const }
    expect(withRole(avg, 'DECIMAL', 'MEASURE').defaultAggregation).toBe('AVG')
  })

  it('a dimension never sends an aggregation', () => {
    expect(toUpdate({ ...toDraft(REGION), defaultAggregation: 'COUNT' }).defaultAggregation).toBeNull()
  })
})

describe('checks', () => {
  it('display name: trimmed 1～64 characters, an emoji counts once', () => {
    expect(checkDisplayName('  ')).toBe('请输入显示名')
    expect(checkDisplayName('a'.repeat(64))).toBeNull()
    expect(checkDisplayName(` ${'a'.repeat(64)} `)).toBeNull()
    expect(checkDisplayName('a'.repeat(65))).toBe('显示名不超过 64 个字符')
    expect(checkDisplayName('😀'.repeat(64))).toBeNull()
  })

  it('description: at most 500 characters', () => {
    expect(checkFieldDescription('x'.repeat(500))).toBeNull()
    expect(checkFieldDescription('x'.repeat(501))).toBe('描述不超过 500 个字符')
  })

  it('a measure needs an aggregation its type allows', () => {
    expect(checkAggregation({ ...toDraft(AMOUNT), defaultAggregation: null }, 'DECIMAL')).toBe('请选择默认聚合')
    expect(checkAggregation({ ...toDraft(REGION), role: 'MEASURE', defaultAggregation: 'SUM' }, 'STRING')).toBe('这个类型不能用该聚合')
    expect(checkAggregation(toDraft(AMOUNT), 'DECIMAL')).toBeNull()
    expect(checkAggregation(toDraft(PAYLOAD), 'UNKNOWN')).toBeNull()
  })

  it('draftErrors keys errors by the backend paths', () => {
    const fields = ordersDataset.fields
    const drafts = fields.map(toDraft)
    drafts[0] = { ...drafts[0], displayName: '' }
    drafts[3] = { ...drafts[3], defaultAggregation: null }
    expect(draftErrors(fields, drafts)).toEqual({
      'fields[0].displayName': '请输入显示名',
      'fields[3].defaultAggregation': '请选择默认聚合',
    })
    expect(draftErrors(fields, fields.map(toDraft))).toEqual({})
  })

  // Each accepted path must have a place in the table (DatasetDetailView.spec checks they show),
  // otherwise useFieldErrors would drop the error silently (PR #162 review).
  it('FIELD_PATH matches exactly the four field paths the table shows', () => {
    for (const key of ['displayName', 'role', 'defaultAggregation', 'description']) {
      expect(FIELD_PATH.test(`fields[0].${key}`), key).toBe(true)
      expect(FIELD_PATH.test(`fields[12].${key}`), key).toBe(true)
    }
    for (const path of ['fields[0].id', 'fields[0].hidden', 'fields[0]', 'fields', 'name', 'version', 'xfields[0].role']) {
      expect(FIELD_PATH.test(path), path).toBe(false)
    }
  })
})
