// Spec checks against the shared samples (架构 §5.3, docs/03-设计/spec-samples/README.md):
// every valid/ sample passes; every invalid/ sample's first issue is its expected path and reason;
// every order/ sample (two problems on purpose) reports at least two issues, the expected one first.
import { describe, expect, it } from 'vitest'
import type { ChartSpecErrorReason, DataType } from '../../api/types'
import { checkSpec, validateSpec, type SpecField, type SpecValidationContext } from '../validate'

interface Fixture {
  maxRows: number
  datasets: { id: number; fields: { id: number; dataType: DataType }[] }[]
}
interface ValidSample {
  description: string
  spec: unknown
}
interface InvalidSample extends ValidSample {
  expect: { path: string; reason: ChartSpecErrorReason }
}

const SAMPLES = '../../../../docs/03-设计/spec-samples'
const fixture = Object.values(
  import.meta.glob<Fixture>('../../../../docs/03-设计/spec-samples/dataset-fixture.json', {
    eager: true,
    import: 'default',
  }),
)[0]
const valid = Object.entries(
  import.meta.glob<ValidSample>('../../../../docs/03-设计/spec-samples/valid/*.json', {
    eager: true,
    import: 'default',
  }),
).map(([path, sample]) => [path.slice(SAMPLES.length + 1), sample] as const)
const invalid = Object.entries(
  import.meta.glob<InvalidSample>('../../../../docs/03-设计/spec-samples/invalid/*.json', {
    eager: true,
    import: 'default',
  }),
).map(([path, sample]) => [path.slice(SAMPLES.length + 1), sample] as const)

const order = Object.entries(
  import.meta.glob<InvalidSample>('../../../../docs/03-设计/spec-samples/order/*.json', {
    eager: true,
    import: 'default',
  }),
).map(([path, sample]) => [path.slice(SAMPLES.length + 1), sample] as const)

const ctx: SpecValidationContext = {
  fieldsOf: (id) => fixture.datasets.find((d) => d.id === id)?.fields,
  maxRows: fixture.maxRows,
}

/** The samples cover every type of the contract, open to users or not (spec-samples/README.md). */
const allTypes: SpecValidationContext = { ...ctx, isChartTypeAvailable: () => true }

describe('spec samples', () => {
  it('finds the samples', () => {
    expect(fixture.datasets.length).toBeGreaterThan(0)
    expect(valid.length).toBeGreaterThanOrEqual(9)
    expect(invalid.length).toBeGreaterThanOrEqual(26)
    expect(order.length).toBeGreaterThanOrEqual(2)
  })

  it.each(valid)('%s passes', (_name, sample) => {
    expect(validateSpec(sample.spec, allTypes)).toEqual([])
  })

  it.each(invalid)('%s reports its path and reason first', (_name, sample) => {
    const issues = validateSpec(sample.spec, allTypes)
    expect(issues.length).toBeGreaterThan(0)
    expect({ path: issues[0].path, reason: issues[0].reason }).toEqual(sample.expect)
    expect(issues[0].message).not.toBe('')
  })

  it.each(order)('%s reports at least two issues, its path and reason first', (_name, sample) => {
    const issues = validateSpec(sample.spec, allTypes)
    expect(issues.length).toBeGreaterThanOrEqual(2)
    expect({ path: issues[0].path, reason: issues[0].reason }).toEqual(sample.expect)
    expect(issues[0].message).not.toBe('')
  })

  it('every invalid sample has exactly one issue (README: one problem per file)', () => {
    for (const [name, sample] of invalid) {
      expect(validateSpec(sample.spec, allTypes).map((i) => `${i.path} ${i.reason}`), name).toHaveLength(1)
    }
  })
})

// Base specs for the cases the samples do not cover. Field IDs are those of dataset-fixture.json:
// 101 region STRING, 102 order_date DATE, 103 created_at DATETIME, 104 amount DECIMAL,
// 105 quantity INTEGER, 106 is_paid BOOLEAN, 107 payload UNKNOWN, 108 STRING.
const bar = () => ({
  specVersion: 1,
  datasetId: 1,
  chartType: 'BAR',
  dimensions: [{ fieldId: 101 }],
  measures: [{ fieldId: 104, aggregation: 'SUM' }],
})
const first = (spec: unknown, c: SpecValidationContext = ctx) => {
  const [i] = validateSpec(spec, c)
  return i && { path: i.path, reason: i.reason }
}
const filter = (fieldId: number, operator: string, values: unknown[]) => ({
  ...bar(),
  filters: [{ fieldId, operator, values }],
})

describe('validateSpec: structure (R1, R2)', () => {
  it('rejects a non-object at the root', () => {
    expect(first(null)).toEqual({ path: '', reason: 'INVALID_STRUCTURE' })
    expect(first([])).toEqual({ path: '', reason: 'INVALID_STRUCTURE' })
  })

  it('reports a missing specVersion as structure, a wrong one as R1', () => {
    const { specVersion: _omit, ...noVersion } = bar()
    void _omit
    expect(first(noVersion)).toEqual({ path: 'specVersion', reason: 'INVALID_STRUCTURE' })
    expect(first({ ...bar(), specVersion: '1' })).toEqual({
      path: 'specVersion',
      reason: 'SPEC_VERSION_UNSUPPORTED',
    })
  })

  it('lists R1 before R2 and stops before the meaning checks', () => {
    const issues = validateSpec({ ...bar(), specVersion: 2, datasetId: 'x', measures: [{ fieldId: 999 }] }, ctx)
    expect(issues.map((i) => `${i.path} ${i.reason}`)).toEqual([
      'specVersion SPEC_VERSION_UNSUPPORTED',
      'datasetId INVALID_STRUCTURE',
      'measures[0].aggregation INVALID_STRUCTURE',
    ])
  })

  it('checks item shapes, enums and ranges with their paths', () => {
    expect(first({ ...bar(), dimensions: [{ fieldId: 0 }] })).toEqual({
      path: 'dimensions[0].fieldId',
      reason: 'INVALID_STRUCTURE',
    })
    expect(first({ ...bar(), dimensions: [{ fieldId: 102, timeGrain: 'HOUR' }] })).toEqual({
      path: 'dimensions[0].timeGrain',
      reason: 'INVALID_STRUCTURE',
    })
    expect(first({ ...bar(), dimensions: 'x' })).toEqual({ path: 'dimensions', reason: 'INVALID_STRUCTURE' })
    expect(first({ ...bar(), measures: [7] })).toEqual({ path: 'measures[0]', reason: 'INVALID_STRUCTURE' })
    expect(first(filter(101, 'LIKE', ['a']))).toEqual({ path: 'filters[0].operator', reason: 'INVALID_STRUCTURE' })
    expect(first(filter(101, 'EQ', [null]))).toEqual({ path: 'filters[0].values[0]', reason: 'INVALID_STRUCTURE' })
    expect(first({ ...bar(), sorts: [{ fieldId: 101, direction: 'UP' }] })).toEqual({
      path: 'sorts[0].direction',
      reason: 'INVALID_STRUCTURE',
    })
    expect(first({ ...bar(), limit: 0 })).toEqual({ path: 'limit', reason: 'INVALID_STRUCTURE' })
    expect(first({ ...bar(), limit: 1.5 })).toEqual({ path: 'limit', reason: 'INVALID_STRUCTURE' })
    expect(first({ ...bar(), options: { orientation: 'DIAGONAL' } })).toEqual({
      path: 'options.orientation',
      reason: 'INVALID_STRUCTURE',
    })
    expect(
      first({ specVersion: 1, datasetId: 1, chartType: 'TABLE', mode: 'DETAIL', columns: [{ fieldId: 101 }], options: { pageSize: 30 } }),
    ).toEqual({ path: 'options.pageSize', reason: 'INVALID_STRUCTURE' })
    expect(first({ specVersion: 1, datasetId: 1, chartType: 'TABLE', columns: [{ fieldId: 101 }] })).toEqual({
      path: 'mode',
      reason: 'INVALID_STRUCTURE',
    })
  })

  it('accepts KPI target null and ignores properties outside the type schema', () => {
    const kpi = { specVersion: 1, datasetId: 1, chartType: 'KPI', measures: [{ fieldId: 104, aggregation: 'SUM' }] }
    expect(validateSpec({ ...kpi, options: { target: null } }, ctx)).toEqual([])
    expect(first({ ...kpi, options: { target: '1' } })).toEqual({ path: 'options.target', reason: 'INVALID_STRUCTURE' })
    // KPI has no sorts or dimensions: present ones are ignored, even when they would be wrong.
    expect(validateSpec({ ...kpi, sorts: 'x', dimensions: [{ fieldId: 999 }] }, ctx)).toEqual([])
  })

  it('reports a chart type that is not available yet like an unknown one', () => {
    const pie = { ...bar(), chartType: 'PIE' }
    expect(validateSpec(pie, ctx)).toEqual([])
    expect(first(pie, { ...ctx, isChartTypeAvailable: (t) => t !== 'PIE' })).toEqual({
      path: 'chartType',
      reason: 'INVALID_STRUCTURE',
    })
  })

  it('names the rows and columns of a pivot table, and says what it can sort by', () => {
    const pivot = {
      specVersion: 1,
      datasetId: 1,
      chartType: 'PIVOT',
      dimensions: [],
      series: [{ fieldId: 101 }, { fieldId: 102 }, { fieldId: 106 }],
      measures: [{ fieldId: 104, aggregation: 'SUM' }],
      sorts: [
        { fieldId: 104, aggregation: 'SUM', direction: 'DESC' },
        { fieldId: 101, direction: 'ASC' },
        { fieldId: 101, direction: 'DESC' },
      ],
    }
    expect(validateSpec(pivot, allTypes).map((i) => `${i.path}: ${i.message}`)).toEqual([
      'dimensions: 行维度应为 1～3 个',
      'series: 列维度应为 0～2 个',
      'sorts[0]: 透视表只能按已选的行维度、列维度排序',
      'sorts[2]: 同一个维度只能设置一次排序',
    ])
  })

  it('PIVOT is open (#440); a type that is not is reported on chartType', () => {
    const pivot = {
      specVersion: 1,
      datasetId: 1,
      chartType: 'PIVOT',
      dimensions: [{ fieldId: 101 }],
      measures: [{ fieldId: 104, aggregation: 'SUM' }],
    }
    expect(validateSpec(pivot, ctx)).toEqual([])
    const withoutPivot = { ...ctx, isChartTypeAvailable: (type: string) => type !== 'PIVOT' }
    expect(validateSpec(pivot, withoutPivot).map(({ path, reason }) => ({ path, reason }))).toEqual([
      { path: 'chartType', reason: 'INVALID_STRUCTURE' },
    ])
  })
})

describe('validateSpec: meaning (R3～R19)', () => {
  it('R6: aggregation per field type', () => {
    const agg = (fieldId: number, aggregation: string) => first({ ...bar(), measures: [{ fieldId, aggregation }] })
    expect(agg(105, 'AVG')).toBeUndefined()
    expect(agg(102, 'MAX')).toBeUndefined()
    expect(agg(102, 'AVG')).toEqual({ path: 'measures[0].aggregation', reason: 'AGGREGATION_NOT_ALLOWED' })
    expect(agg(106, 'COUNT_DISTINCT')).toBeUndefined()
    expect(agg(106, 'MIN')).toEqual({ path: 'measures[0].aggregation', reason: 'AGGREGATION_NOT_ALLOWED' })
    expect(agg(107, 'COUNT')).toEqual({ path: 'measures[0].aggregation', reason: 'AGGREGATION_NOT_ALLOWED' })
  })

  it('R7: time grain on DATETIME is fine, on a series of numbers it is not', () => {
    expect(first({ ...bar(), dimensions: [{ fieldId: 103, timeGrain: 'QUARTER' }] })).toBeUndefined()
    expect(first({ ...bar(), series: [{ fieldId: 105, timeGrain: 'DAY' }] })).toEqual({
      path: 'series[0].timeGrain',
      reason: 'TIME_GRAIN_NOT_ALLOWED',
    })
  })

  it('R8: operators per field type', () => {
    expect(first(filter(106, 'NE', [true]))).toEqual({ path: 'filters[0].operator', reason: 'OPERATOR_NOT_ALLOWED' })
    expect(first(filter(101, 'GT', ['a']))).toEqual({ path: 'filters[0].operator', reason: 'OPERATOR_NOT_ALLOWED' })
    expect(first(filter(105, 'NOT_IN', [1]))).toEqual({ path: 'filters[0].operator', reason: 'OPERATOR_NOT_ALLOWED' })
    expect(first(filter(107, 'IS_NULL', []))).toEqual({ path: 'filters[0].operator', reason: 'OPERATOR_NOT_ALLOWED' })
    expect(first(filter(101, 'NOT_IN', ['a']))).toBeUndefined()
    expect(first(filter(104, 'IN', [1, 2.5]))).toBeUndefined()
  })

  it('R9: IS_NULL takes no values, EQ exactly one; a missing values array counts as empty', () => {
    expect(first(filter(101, 'IS_NULL', ['a']))).toEqual({ path: 'filters[0].values', reason: 'VALUE_COUNT' })
    expect(first(filter(101, 'EQ', ['a', 'b']))).toEqual({ path: 'filters[0].values', reason: 'VALUE_COUNT' })
    expect(first({ ...bar(), filters: [{ fieldId: 101, operator: 'IS_NULL' }] })).toBeUndefined()
    expect(first({ ...bar(), filters: [{ fieldId: 101, operator: 'EQ' }] })).toEqual({
      path: 'filters[0].values',
      reason: 'VALUE_COUNT',
    })
  })

  it('R9 counts the values of every filter, so a filter failing R8 can also fail R9 (file header)', () => {
    const issues = validateSpec(filter(107, 'IS_NULL', ['x']), ctx).map((i) => `${i.path} ${i.reason}`)
    expect(issues).toEqual(['filters[0].operator OPERATOR_NOT_ALLOWED', 'filters[0].values VALUE_COUNT'])
  })

  it('R10: dates must be real calendar dates; DATETIME accepts both formats', () => {
    expect(first(filter(102, 'EQ', ['2026-02-30']))).toEqual({ path: 'filters[0].values[0]', reason: 'VALUE_TYPE_MISMATCH' })
    expect(first(filter(102, 'EQ', ['2026-01-01T00:00:00']))).toEqual({
      path: 'filters[0].values[0]',
      reason: 'VALUE_TYPE_MISMATCH',
    })
    expect(first(filter(103, 'EQ', ['2026-01-01']))).toBeUndefined()
    expect(first(filter(103, 'EQ', ['2026-01-01T24:00:00']))).toEqual({
      path: 'filters[0].values[0]',
      reason: 'VALUE_TYPE_MISMATCH',
    })
    expect(first(filter(103, 'BETWEEN', ['2026-01-01', '2026-01-31']))).toBeUndefined()
    // Years 0001 to 9999 only.
    expect(first(filter(102, 'EQ', ['0000-01-01']))).toEqual({ path: 'filters[0].values[0]', reason: 'VALUE_TYPE_MISMATCH' })
    expect(first(filter(103, 'EQ', ['0000-12-31T23:59:59']))).toEqual({
      path: 'filters[0].values[0]',
      reason: 'VALUE_TYPE_MISMATCH',
    })
    expect(first(filter(102, 'EQ', ['0001-01-01']))).toBeUndefined()
    expect(first(filter(103, 'EQ', ['9999-12-31T23:59:59']))).toBeUndefined()
    expect(first(filter(104, 'EQ', ['1']))).toEqual({ path: 'filters[0].values[0]', reason: 'VALUE_TYPE_MISMATCH' })
    expect(first(filter(101, 'EQ', [1]))).toEqual({ path: 'filters[0].values[0]', reason: 'VALUE_TYPE_MISMATCH' })
  })

  it('R11: limit up to maxRows; maxRows defaults to 10000', () => {
    const { maxRows: _omit, ...noMax } = ctx
    void _omit
    expect(first({ ...bar(), limit: 10000 }, noMax)).toBeUndefined()
    expect(first({ ...bar(), limit: 10001 }, noMax)).toEqual({ path: 'limit', reason: 'LIMIT_EXCEEDED' })
    expect(first({ ...bar(), limit: 501 }, { ...ctx, maxRows: 500 })).toEqual({ path: 'limit', reason: 'LIMIT_EXCEEDED' })
  })

  it('R12: at most 3 sort keys; keys must match selected items', () => {
    const sort = { fieldId: 101, direction: 'ASC' }
    expect(first({ ...bar(), sorts: [sort, sort, sort, sort] })).toEqual({ path: 'sorts', reason: 'SORT_KEY_INVALID' })
    expect(first({ ...bar(), sorts: [{ fieldId: 104, direction: 'ASC' }] })).toEqual({
      path: 'sorts[0]',
      reason: 'SORT_KEY_INVALID',
    })
    expect(first({ ...bar(), series: [{ fieldId: 106 }], sorts: [{ fieldId: 106, direction: 'DESC' }] })).toBeUndefined()
    const detail = { specVersion: 1, datasetId: 1, chartType: 'TABLE', mode: 'DETAIL', columns: [{ fieldId: 104 }] }
    expect(first({ ...detail, sorts: [{ fieldId: 104, direction: 'ASC' }] })).toBeUndefined()
    expect(first({ ...detail, sorts: [{ fieldId: 104, aggregation: 'SUM', direction: 'ASC' }] })).toEqual({
      path: 'sorts[0]',
      reason: 'SORT_KEY_INVALID',
    })
  })

  it('R13: a field used as dimension and series; a repeated detail column', () => {
    expect(first({ ...bar(), series: [{ fieldId: 101 }] })).toEqual({ path: 'series[0]', reason: 'DUPLICATE_FIELD' })
    expect(
      first({ specVersion: 1, datasetId: 1, chartType: 'TABLE', mode: 'DETAIL', columns: [{ fieldId: 101 }, { fieldId: 101 }] }),
    ).toEqual({ path: 'columns[1]', reason: 'DUPLICATE_FIELD' })
    // Same field with different aggregations is fine.
    expect(
      first({ ...bar(), measures: [{ fieldId: 104, aggregation: 'SUM' }, { fieldId: 104, aggregation: 'AVG' }] }),
    ).toBeUndefined()
  })

  it('R15: table channel counts per mode', () => {
    const table = { specVersion: 1, datasetId: 1, chartType: 'TABLE' }
    expect(first({ ...table, mode: 'DETAIL' })).toEqual({ path: 'columns', reason: 'CHANNEL_COUNT' })
    const wide: SpecValidationContext = {
      fieldsOf: () => Array.from({ length: 60 }, (_, i) => ({ id: i + 1, dataType: 'STRING' as const })),
    }
    const columns = (n: number) => Array.from({ length: n }, (_, i) => ({ fieldId: i + 1 }))
    expect(first({ ...table, mode: 'DETAIL', columns: columns(50) }, wide)).toBeUndefined()
    expect(first({ ...table, mode: 'DETAIL', columns: columns(51) }, wide)).toEqual({
      path: 'columns',
      reason: 'CHANNEL_COUNT',
    })
    expect(first({ ...table, mode: 'AGGREGATE', columns: [{ fieldId: 101 }], dimensions: [{ fieldId: 101 }] })).toEqual({
      path: 'columns',
      reason: 'CHANNEL_COUNT',
    })
    expect(first({ ...table, mode: 'AGGREGATE', measures: [{ fieldId: 105, aggregation: 'COUNT' }] })).toBeUndefined()
  })

  it('R5: KPI and PIE channel counts', () => {
    expect(first({ specVersion: 1, datasetId: 1, chartType: 'KPI', measures: [] })).toEqual({
      path: 'measures',
      reason: 'CHANNEL_COUNT',
    })
    expect(
      first({ ...bar(), chartType: 'PIE', dimensions: [{ fieldId: 101 }, { fieldId: 108 }] }),
    ).toEqual({ path: 'dimensions', reason: 'CHANNEL_COUNT' })
    expect(first({ ...bar(), series: [{ fieldId: 106 }, { fieldId: 108 }] })).toEqual({
      path: 'series',
      reason: 'CHANNEL_COUNT',
    })
  })

  it('R17: IN takes at most 1000 values; R9 reports more than one value for EQ instead', () => {
    const many = Array.from({ length: 1001 }, (_, i) => `v${i}`)
    expect(first(filter(101, 'IN', many))).toEqual({ path: 'filters[0].values', reason: 'VALUE_COUNT' })
    expect(validateSpec(filter(101, 'IN', many.slice(0, 1000)), ctx)).toEqual([])
  })

  it('R18: a 1000-character string is fine', () => {
    expect(first(filter(101, 'EQ', ['x'.repeat(1000)]))).toBeUndefined()
  })

  it('R19: no sorting by an UNKNOWN detail column; keys failing R4 / R12 are not checked again', () => {
    const detail = {
      specVersion: 1,
      datasetId: 1,
      chartType: 'TABLE',
      mode: 'DETAIL',
      columns: [{ fieldId: 107 }, { fieldId: 101 }],
    }
    const issues = (spec: unknown) => validateSpec(spec, ctx).map((i) => `${i.path} ${i.reason}`)
    expect(
      issues({ ...detail, sorts: [{ fieldId: 101, direction: 'ASC' }, { fieldId: 107, direction: 'DESC' }] }),
    ).toEqual(['sorts[1].fieldId SORT_FIELD_TYPE_UNSUPPORTED'])
    // 107 not among the columns: R12 only.
    expect(issues({ ...detail, columns: [{ fieldId: 101 }], sorts: [{ fieldId: 107, direction: 'ASC' }] })).toEqual([
      'sorts[0] SORT_KEY_INVALID',
    ])
    // With an aggregation in detail mode: R12 only.
    expect(issues({ ...detail, sorts: [{ fieldId: 107, aggregation: 'COUNT', direction: 'ASC' }] })).toEqual([
      'sorts[0] SORT_KEY_INVALID',
    ])
    // UNKNOWN as a dimension of an aggregate table: R14 only.
    expect(
      issues({
        specVersion: 1,
        datasetId: 1,
        chartType: 'TABLE',
        mode: 'AGGREGATE',
        dimensions: [{ fieldId: 107 }],
        sorts: [{ fieldId: 107, direction: 'ASC' }],
      }),
    ).toEqual(['dimensions[0].fieldId FIELD_TYPE_UNSUPPORTED'])
    // R19 comes after R18.
    expect(
      issues({
        ...detail,
        filters: [{ fieldId: 101, operator: 'EQ', values: ['x'.repeat(1001)] }],
        sorts: [{ fieldId: 107, direction: 'ASC' }],
      }),
    ).toEqual(['filters[0].values[0] VALUE_TYPE_MISMATCH', 'sorts[0].fieldId SORT_FIELD_TYPE_UNSUPPORTED'])
  })

  it('lists issues rule by rule, not property by property', () => {
    const spec = {
      ...bar(),
      measures: [{ fieldId: 101, aggregation: 'SUM' }],
      filters: [{ fieldId: 999, operator: 'EQ', values: [1] }],
    }
    expect(validateSpec(spec, ctx).map((i) => `${i.path} ${i.reason}`)).toEqual([
      'filters[0].fieldId FIELD_NOT_FOUND',
      'measures[0].aggregation AGGREGATION_NOT_ALLOWED',
    ])
  })

  it('reports R5 and R16 on the same path once', () => {
    const spec = { ...bar(), measures: [], series: [{ fieldId: 106 }] }
    expect(validateSpec(spec, ctx).map((i) => `${i.path} ${i.reason}`)).toEqual(['measures CHANNEL_COUNT'])
  })
})

describe('checkSpec', () => {
  it('returns the spec once the structure is valid, and the fields once the dataset exists', () => {
    const fields: SpecField[] = [{ id: 101, dataType: 'STRING' }]
    const c: SpecValidationContext = { fieldsOf: (id) => (id === 1 ? fields : undefined) }
    expect(checkSpec({ ...bar(), chartType: 'X' }, c)).toMatchObject({ spec: null, fields: null })
    expect(checkSpec({ ...bar(), datasetId: 2 }, c)).toMatchObject({ spec: { ...bar(), datasetId: 2 }, fields: null })
    const ok = checkSpec(bar(), c)
    expect(ok.spec).toEqual(bar())
    expect(ok.fields).toBe(fields)
    expect(ok.issues.map((i) => i.reason)).toEqual(['FIELD_NOT_FOUND'])
  })
})
