import { describe, expect, it } from 'vitest'
import { defineComponent } from 'vue'
import type { DatasetField } from '../../../api/types'
import { createChartTypeRegistry, type AnyChartTypeModule } from '../../../charts/index'
import { ordersDataset } from '../../../test/fixtures/datasets'
import {
  addField,
  aggregationsFor,
  buildSpec,
  emptyFieldZone,
  fieldGroups,
  moveBetweenZones,
  moveItem,
  placeIssues,
  removeItem,
  setAggregation,
  setTimeGrain,
  timeGrainsFor,
  validateFieldZone,
  type EditResult,
  type FieldZoneValue,
} from '../fieldZoneState'

const fields = ordersDataset.fields
const field = (id: number): DatasetField => {
  const f = fields.find((x) => x.id === id)
  if (!f) throw new Error(`no field ${id}`)
  return f
}
const REGION = field(101)
const ORDER_DATE = field(102)
const CREATED_AT = field(103)
const AMOUNT = field(104)
const IS_PAID = field(106)
const PAYLOAD = field(107)

function ok(result: EditResult): FieldZoneValue {
  if (!result.ok) throw new Error(result.reason)
  return result.value
}

/** A registry with a BAR module that adds no checks of its own. */
function barRegistry() {
  const registry = createChartTypeRegistry()
  const bar: AnyChartTypeModule = {
    type: 'BAR',
    label: '柱状图',
    icon: defineComponent({ render: () => null }),
    channels: [],
    defaultOptions: () => ({}),
    styleOptions: [],
    validate: () => [],
    render: () => ({ kind: 'kpi', label: '', value: null, dataType: 'DECIMAL' }),
    migrateFrom: () => ({ spec: { specVersion: 1, chartType: 'BAR', datasetId: 1, dimensions: [], measures: [] }, dropped: [] }),
  }
  registry.register(bar)
  return registry
}

describe('fieldGroups', () => {
  it('groups visible fields by role in ordinal order, leaving hidden ones out', () => {
    const groups = fieldGroups(fields)
    expect(groups.dimensions.map((f) => f.id)).toEqual([101, 102, 103, 106, 108])
    expect(groups.measures.map((f) => f.id)).toEqual([104, 105])
  })

  it('searches display and column names, ignoring case and surrounding blanks', () => {
    expect(fieldGroups(fields, ' 金额 ').measures.map((f) => f.id)).toEqual([104])
    expect(fieldGroups(fields, 'ORDER').dimensions.map((f) => f.id)).toEqual([102])
    expect(fieldGroups(fields, 'note').dimensions.map((f) => f.id)).toEqual([108])
  })

  it('never shows a hidden field, even when it matches', () => {
    const groups = fieldGroups(fields, 'payload')
    expect([...groups.dimensions, ...groups.measures]).toEqual([])
  })
})

describe('choices per type', () => {
  it('lists only the aggregations the field type allows', () => {
    expect(aggregationsFor(AMOUNT)).toEqual(['SUM', 'AVG', 'MIN', 'MAX', 'COUNT', 'COUNT_DISTINCT'])
    expect(aggregationsFor(ORDER_DATE)).toEqual(['MIN', 'MAX', 'COUNT', 'COUNT_DISTINCT'])
    expect(aggregationsFor(REGION)).toEqual(['COUNT', 'COUNT_DISTINCT'])
  })

  it('offers time grains only on date and datetime fields', () => {
    expect(timeGrainsFor(ORDER_DATE)).toEqual(['DAY', 'WEEK', 'MONTH', 'QUARTER', 'YEAR'])
    expect(timeGrainsFor(CREATED_AT)).toHaveLength(5)
    expect(timeGrainsFor(REGION)).toEqual([])
  })
})

describe('addField', () => {
  it('adds a dimension, once per field', () => {
    const v = ok(addField(emptyFieldZone(), REGION, 'dimensions'))
    expect(v.dimensions).toEqual([{ fieldId: 101 }])
    const again = addField(v, REGION, 'dimensions')
    expect(again).toEqual({ ok: false, reason: '「区域」已在「维度」区' })
  })

  it('lets a measure field be a dimension', () => {
    expect(ok(addField(emptyFieldZone(), AMOUNT, 'dimensions')).dimensions).toEqual([{ fieldId: 104 }])
  })

  it('gives a measure field its default aggregation', () => {
    expect(ok(addField(emptyFieldZone(), AMOUNT, 'measures')).measures).toEqual([{ fieldId: 104, aggregation: 'SUM' }])
  })

  it('gives a dimension field COUNT_DISTINCT in the measure zone', () => {
    expect(ok(addField(emptyFieldZone(), REGION, 'measures')).measures).toEqual([
      { fieldId: 101, aggregation: 'COUNT_DISTINCT' },
    ])
  })

  it('picks the next unused aggregation for a field already measured, until none is left', () => {
    let v = emptyFieldZone()
    for (let i = 0; i < 6; i++) v = ok(addField(v, AMOUNT, 'measures'))
    expect(v.measures.map((m) => m.aggregation)).toEqual(['SUM', 'AVG', 'MIN', 'MAX', 'COUNT', 'COUNT_DISTINCT'])
    expect(addField(v, AMOUNT, 'measures')).toEqual({ ok: false, reason: '「金额」的每种聚合方式都已在「度量」区' })
  })

  it('adds a filter with the first allowed operator and no values', () => {
    let v = ok(addField(emptyFieldZone(), IS_PAID, 'filters'))
    v = ok(addField(v, IS_PAID, 'filters'))
    expect(v.filters).toEqual([
      { fieldId: 106, operator: 'EQ', values: [] },
      { fieldId: 106, operator: 'EQ', values: [] },
    ])
  })

  it('refuses UNKNOWN fields in every zone', () => {
    for (const zone of ['dimensions', 'measures', 'filters'] as const) {
      const r = addField(emptyFieldZone(), PAYLOAD, zone)
      expect(r.ok, zone).toBe(false)
    }
  })

  it('inserts before the given position, clamped', () => {
    let v = ok(addField(emptyFieldZone(), REGION, 'dimensions'))
    v = ok(addField(v, ORDER_DATE, 'dimensions', 0))
    v = ok(addField(v, IS_PAID, 'dimensions', 99))
    expect(v.dimensions.map((d) => d.fieldId)).toEqual([102, 101, 106])
  })

  it('does not change the value it was given', () => {
    const v = emptyFieldZone()
    addField(v, REGION, 'dimensions')
    expect(v).toEqual(emptyFieldZone())
  })
})

describe('remove and reorder', () => {
  const three: FieldZoneValue = {
    ...emptyFieldZone(),
    dimensions: [{ fieldId: 101 }, { fieldId: 102 }, { fieldId: 106 }],
  }
  const ids = (v: FieldZoneValue) => v.dimensions.map((d) => d.fieldId)

  it('removes an item', () => {
    expect(ids(removeItem(three, 'dimensions', 1))).toEqual([101, 106])
  })

  it.each([
    [0, 3, [102, 106, 101]],
    [0, 2, [102, 101, 106]],
    [2, 0, [106, 101, 102]],
    [1, 0, [102, 101, 106]],
    [2, -5, [106, 101, 102]],
  ])('moves item %i before position %i', (from, before, expected) => {
    expect(ids(moveItem(three, 'dimensions', from, before))).toEqual(expected)
  })

  it('returns the same value for a move that changes nothing', () => {
    expect(moveItem(three, 'dimensions', 1, 1)).toBe(three)
    expect(moveItem(three, 'dimensions', 1, 2)).toBe(three)
    expect(moveItem(three, 'dimensions', 5, 0)).toBe(three)
  })

  it('moves an item to another zone, converting it', () => {
    const v = ok(moveBetweenZones(three, 'dimensions', 0, 'measures', undefined, REGION))
    expect(ids(v)).toEqual([102, 106])
    expect(v.measures).toEqual([{ fieldId: 101, aggregation: 'COUNT_DISTINCT' }])
  })

  it('leaves both zones alone when the target refuses the field', () => {
    const v: FieldZoneValue = { ...three, filters: [{ fieldId: 101, operator: 'EQ', values: [] }] }
    const r = moveBetweenZones(v, 'filters', 0, 'dimensions', 0, REGION)
    expect(r).toEqual({ ok: false, reason: '「区域」已在「维度」区' })
    expect(v.filters).toHaveLength(1)
    expect(ids(v)).toEqual([101, 102, 106])
  })

  it('reorders within a zone through moveBetweenZones too', () => {
    expect(ids(ok(moveBetweenZones(three, 'dimensions', 0, 'dimensions', 3, REGION)))).toEqual([102, 106, 101])
  })
})

describe('aggregation and time grain', () => {
  it('sets the aggregation of one measure', () => {
    const v = ok(addField(ok(addField(emptyFieldZone(), AMOUNT, 'measures')), REGION, 'measures'))
    expect(setAggregation(v, 0, 'AVG').measures).toEqual([
      { fieldId: 104, aggregation: 'AVG' },
      { fieldId: 101, aggregation: 'COUNT_DISTINCT' },
    ])
  })

  it('sets and clears a time grain', () => {
    const v = ok(addField(emptyFieldZone(), ORDER_DATE, 'dimensions'))
    const monthly = setTimeGrain(v, 0, 'MONTH')
    expect(monthly.dimensions).toEqual([{ fieldId: 102, timeGrain: 'MONTH' }])
    expect(setTimeGrain(monthly, 0, null).dimensions).toEqual([{ fieldId: 102 }])
  })
})

describe('validateFieldZone', () => {
  const registry = barRegistry()
  const ctx = { registry, chartType: 'BAR' as const, datasetId: 1, fields }

  it('builds the spec around the value', () => {
    const v = ok(addField(emptyFieldZone(), REGION, 'dimensions'))
    expect(buildSpec(v, { ...ctx, specRest: { limit: 10, chartType: 'LINE' } })).toEqual({
      limit: 10,
      specVersion: 1,
      chartType: 'BAR',
      datasetId: 1,
      dimensions: [{ fieldId: 101 }],
      measures: [],
      filters: [],
    })
  })

  it('passes a complete bar chart', () => {
    let v = ok(addField(emptyFieldZone(), REGION, 'dimensions'))
    v = ok(addField(v, AMOUNT, 'measures'))
    expect(validateFieldZone(v, ctx)).toEqual([])
  })

  it('reports channel counts and filter values through the registry', () => {
    const v = ok(addField(emptyFieldZone(), REGION, 'filters'))
    expect(validateFieldZone(v, ctx).map((i) => [i.path, i.reason])).toEqual([
      ['dimensions', 'CHANNEL_COUNT'],
      ['measures', 'CHANNEL_COUNT'],
      ['filters[0].values', 'VALUE_COUNT'],
    ])
  })

  it('accepts hidden fields already in the spec', () => {
    const v: FieldZoneValue = {
      dimensions: [{ fieldId: 101 }],
      measures: [{ fieldId: 107, aggregation: 'COUNT' }],
      filters: [],
    }
    // UNKNOWN allows no aggregation (R6), but the field is found (R4): no FIELD_NOT_FOUND.
    expect(validateFieldZone(v, ctx).map((i) => i.reason)).toEqual(['AGGREGATION_NOT_ALLOWED'])
  })

  it('reports an unregistered chart type', () => {
    const v = emptyFieldZone()
    expect(validateFieldZone(v, { ...ctx, chartType: 'PIE' }).map((i) => i.path)).toEqual(['chartType'])
  })
})

describe('placeIssues', () => {
  it('sorts issues into zones, items and the rest', () => {
    const issue = (path: string) => ({ path, reason: 'CHANNEL_COUNT' as const, message: path })
    const placed = placeIssues([
      issue('measures'),
      issue('measures[1].aggregation'),
      issue('filters[0].values[1]'),
      issue('dimensions[2]'),
      issue('chartType'),
      issue('sorts[0]'),
      issue('dimensionsX'),
    ])
    expect(placed.zones.measures.map((i) => i.path)).toEqual(['measures'])
    expect(placed.items.measures.get(1)?.map((i) => i.path)).toEqual(['measures[1].aggregation'])
    expect(placed.items.filters.get(0)?.map((i) => i.path)).toEqual(['filters[0].values[1]'])
    expect(placed.items.dimensions.get(2)?.map((i) => i.path)).toEqual(['dimensions[2]'])
    expect(placed.other.map((i) => i.path)).toEqual(['chartType', 'sorts[0]', 'dimensionsX'])
  })
})

describe('series and detail columns (#146: zones from the chart type channels)', () => {
  it('keeps dimensions and series one set (R13) and refuses UNKNOWN there (R14)', () => {
    const v = ok(addField(emptyFieldZone(), REGION, 'dimensions'))
    expect(addField(v, REGION, 'series')).toEqual({ ok: false, reason: '「区域」已在「维度」区' })
    // Named as the chart type shows them, e.g. the rows of a pivot table.
    expect(addField(v, REGION, 'series', undefined, [{ key: 'dimensions', label: '行' }])).toEqual({
      ok: false,
      reason: '「区域」已在「行」区',
    })
    const withSeries = ok(addField(v, ORDER_DATE, 'series'))
    expect(withSeries.series).toEqual([{ fieldId: 102 }])
    expect(addField(withSeries, ORDER_DATE, 'dimensions')).toEqual({ ok: false, reason: '「下单日期」已在「系列」区' })
    expect(addField(v, PAYLOAD, 'series')).toEqual({ ok: false, reason: '「原始报文」是未知类型，不能作为维度' })
  })

  it('takes UNKNOWN fields as detail columns, once each', () => {
    const v = ok(addField(emptyFieldZone(), PAYLOAD, 'columns'))
    expect(v.columns).toEqual([{ fieldId: 107 }])
    expect(addField(v, PAYLOAD, 'columns')).toEqual({ ok: false, reason: '「原始报文」已在「列」区' })
  })

  it('moves, removes and re-grains items of a zone the value did not have yet', () => {
    const v = ok(addField(ok(addField(emptyFieldZone(), REGION, 'columns')), AMOUNT, 'columns'))
    expect(moveItem(v, 'columns', 1, 0).columns).toEqual([{ fieldId: 104 }, { fieldId: 101 }])
    expect(removeItem(v, 'columns', 0).columns).toEqual([{ fieldId: 104 }])
    const s = ok(addField(emptyFieldZone(), CREATED_AT, 'series'))
    expect(setTimeGrain(s, 0, 'MONTH', 'series').series).toEqual([{ fieldId: 103, timeGrain: 'MONTH' }])
    const moved = ok(moveBetweenZones(s, 'series', 0, 'dimensions', undefined, CREATED_AT))
    expect(moved).toMatchObject({ dimensions: [{ fieldId: 103 }], series: [] })
  })

  it('builds the spec with only the lists the value has', () => {
    const ctx = { registry: barRegistry(), chartType: 'BAR' as const, datasetId: 1, fields }
    expect(buildSpec(emptyFieldZone(), ctx)).not.toHaveProperty('series')
    expect(buildSpec({ ...emptyFieldZone(), series: [{ fieldId: 101 }] }, ctx)).toHaveProperty('series', [
      { fieldId: 101 },
    ])
  })

  it('places issues of series and columns on their zones', () => {
    const issue = (path: string) => ({ path, reason: 'CHANNEL_COUNT' as const, message: path })
    const placed = placeIssues([issue('series'), issue('columns[0].fieldId')])
    expect(placed.zones.series.map((i) => i.path)).toEqual(['series'])
    expect(placed.items.columns.get(0)?.map((i) => i.path)).toEqual(['columns[0].fieldId'])
  })
})
