// Type conformance of fixtures is checked by `satisfies` at typecheck time.
// These tests cover the invariants the type system cannot express.
import { describe, expect, it } from 'vitest'
import type { ChartSpec, DatasetField, QueryResult } from '../../../api/types'
import { chartSamples } from '../chartSamples'
import {
  datasetPage,
  ordersDataset,
  ordersPreview,
  productsDataset,
  sqlDryRunResult,
  sqlOrdersDataset,
  sqlOrdersDatasetForEditor,
  sqlOrdersSummary,
} from '../datasets'
import { FIXTURE_MARKER_PREFIX, hasFixtureMarker, markFixture } from '../marker'
import * as metadata from '../metadata'
import * as queryResults from '../queryResults'
import { currentUsers, userPage } from '../users'

const { barRegionAmount } = queryResults

// Every fixture module, so a new one cannot skip the marker (#68, `npm run check:dist`).
const modules = Object.entries(
  import.meta.glob<Record<string, unknown>>(['../*.ts', '!../marker.ts'], { eager: true }),
)

describe('fixture markers (npm run check:dist)', () => {
  it('finds the fixture modules', () => {
    expect(modules.map(([path]) => path)).toEqual(
      expect.arrayContaining(['../datasets.ts', '../datasources.ts', '../queryResults.ts', '../users.ts']),
    )
  })

  it('each module exports its own FIXTURE_MARKER with the prefix check-dist looks for', () => {
    const markers = modules.map(([, m]) => m.FIXTURE_MARKER)
    for (const marker of markers) {
      expect(marker).toEqual(expect.stringMatching(new RegExp(`^${FIXTURE_MARKER_PREFIX}:\\w+$`)))
    }
    expect(new Set(markers).size).toBe(markers.length)
  })

  it.each(modules)('%s: every exported value carries the marker', (_path, m) => {
    const marker = m.FIXTURE_MARKER as string
    for (const [name, value] of Object.entries(m)) {
      if (name === 'FIXTURE_MARKER') continue
      expect(typeof value, name).toBe('object')
      expect(hasFixtureMarker(value as object, marker), name).toBe(true)
    }
  })

  it('the marker is invisible to equality, spreading and JSON', () => {
    const marked = markFixture({ a: 1 }, `${FIXTURE_MARKER_PREFIX}:test`)
    expect(marked).toStrictEqual({ a: 1 })
    expect({ ...marked }).not.toHaveProperty(`${FIXTURE_MARKER_PREFIX}:test`)
    expect(JSON.stringify(marked)).toBe('{"a":1}')
  })
})

describe('query result fixtures', () => {
  const results = Object.entries(queryResults).filter(([name]) => name !== 'FIXTURE_MARKER') as [string, QueryResult][]

  it('covers every result fixture', () => {
    expect(results.map(([name]) => name)).toEqual(expect.arrayContaining(['barRegionAmount', 'emptyResult', 'lineMonthSeries', 'kpiTarget']))
  })

  it.each(results)('%s: rowCount and row width match columns', (_name, result) => {
    expect(result.rowCount).toBe(result.rows.length)
    expect(result.rows.length).toBeLessThanOrEqual(result.limit)
    for (const row of result.rows) {
      expect(row).toHaveLength(result.columns.length)
    }
  })

  it('column keys are unique', () => {
    const keys = barRegionAmount.columns.map((c) => c.key)
    expect(new Set(keys).size).toBe(keys.length)
  })
})

describe('metadata fixtures', () => {
  const previews: [string, QueryResult][] = [
    ['productsPreview', metadata.productsPreview],
    ['regionsPreview', metadata.regionsPreview],
  ]

  it.each(previews)('%s: rowCount and row width match columns; UNKNOWN cells are null', (_name, result) => {
    expect(result.rowCount).toBe(result.rows.length)
    expect(result.rows.length).toBeLessThanOrEqual(result.limit)
    for (const row of result.rows) {
      expect(row).toHaveLength(result.columns.length)
      result.columns.forEach((c, i) => {
        if (c.dataType === 'UNKNOWN') expect(row[i]).toBeNull()
      })
    }
  })

  it('tables are sorted by schema, then name; total matches', () => {
    const { items, total } = metadata.sampleTables
    const keys = items.map((t) => `${t.schema}.${t.name}`)
    expect(keys).toEqual([...keys].sort())
    expect(total).toBe(items.length)
  })
})

describe('chart samples (dev:fixtures sample page)', () => {
  const docs = import.meta.glob<{ spec: ChartSpec }>('../../../../../docs/03-设计/spec-samples/valid/*.json', {
    eager: true,
    import: 'default',
  })

  it('one sample per built-in chart type: table, bar, line, KPI, pie, pivot', () => {
    expect(chartSamples.map((s) => s.spec.chartType)).toEqual(['TABLE', 'BAR', 'LINE', 'KPI', 'PIE', 'PIVOT'])
  })

  it.each(chartSamples.map((s) => [s.sample, s] as const))('%s: the spec is the one in spec-samples', (name, s) => {
    const entry = Object.entries(docs).find(([path]) => path.endsWith(`/${name}.json`))
    expect(entry, name).toBeDefined()
    expect(s.spec).toEqual(entry?.[1].spec)
  })
})

describe('user fixtures', () => {
  it('one current user per role, keyed by its role', () => {
    for (const [role, user] of Object.entries(currentUsers)) {
      expect(user.role).toBe(role)
    }
  })

  it('page total matches items', () => {
    expect(userPage.total).toBe(userPage.items.length)
  })
})

interface SharedFixture {
  datasets: { id: number; name: string; kind: string; fields: Record<string, unknown>[] }[]
}

// The frontend's copy of the shared dataset (spec-samples, 架构 §5.3) must not drift from it.
const shared = Object.values(
  import.meta.glob<SharedFixture>('../../../../../docs/03-设计/spec-samples/dataset-fixture.json', {
    eager: true,
    import: 'default',
  }),
)[0]

describe('dataset fixtures', () => {
  it('ordersDataset matches dataset 1 of spec-samples/dataset-fixture.json', () => {
    const expected = shared.datasets.find((d) => d.id === ordersDataset.id)
    expect(expected).toBeDefined()
    expect({ name: ordersDataset.name, kind: ordersDataset.kind }).toEqual({
      name: expected?.name,
      kind: expected?.kind,
    })
    const keys = ['id', 'columnName', 'dataType', 'role', 'defaultAggregation', 'hidden'] as const
    const pick = (f: Record<string, unknown>) => Object.fromEntries(keys.map((k) => [k, f[k]]))
    expect(ordersDataset.fields.map(pick)).toEqual(expected?.fields.map(pick))
  })

  it('fields are in ordinal order', () => {
    for (const d of [ordersDataset, productsDataset, sqlOrdersDataset, sqlOrdersDatasetForEditor]) {
      expect(d.fields.map((f) => f.ordinal)).toEqual(d.fields.map((_, i) => i + 1))
    }
  })

  it('SQL dataset fixtures match US-33 contract (ADMIN sees sql, EDITOR does not)', () => {
    expect(sqlOrdersDataset.kind).toBe('SQL')
    expect(sqlOrdersDataset.source).toBeNull()
    expect(sqlOrdersDataset.sql).toBeTruthy()
    expect(sqlOrdersDatasetForEditor.kind).toBe('SQL')
    expect(sqlOrdersDatasetForEditor.source).toBeNull()
    expect('sql' in sqlOrdersDatasetForEditor).toBe(false)
    expect(sqlOrdersSummary.kind).toBe('SQL')
    expect(sqlOrdersSummary.source).toBeNull()
    expect(sqlDryRunResult.rowCount).toBe(sqlDryRunResult.rows.length)
    for (const col of sqlDryRunResult.columns) expect(col.fieldId).toBeNull()
    for (const row of sqlDryRunResult.rows) expect(row).toHaveLength(sqlDryRunResult.columns.length)
  })

  it('productsDataset has the US-30 defaults for the columns of sample.products', () => {
    expect(productsDataset.fields.map((f) => [f.columnName, f.dataType])).toEqual(
      metadata.productColumns.map((c) => [c.name, c.dataType]),
    )
    const fields: DatasetField[] = productsDataset.fields
    for (const f of fields) {
      const numeric = f.dataType === 'INTEGER' || f.dataType === 'DECIMAL'
      expect(f.displayName).toBe(f.columnName)
      expect(f.role).toBe(numeric ? 'MEASURE' : 'DIMENSION')
      expect(f.defaultAggregation).toBe(numeric ? 'SUM' : null)
      expect(f.hidden).toBe(f.dataType === 'UNKNOWN')
    }
  })

  it('datasetPage summarises the datasets; total matches', () => {
    expect(datasetPage.items.map((s) => [s.id, s.fieldCount, s.version])).toEqual([
      [productsDataset.id, productsDataset.fields.length, productsDataset.version],
      [ordersDataset.id, ordersDataset.fields.length, ordersDataset.version],
    ])
    expect(datasetPage.total).toBe(datasetPage.items.length)
  })

  it('ordersPreview: visible fields only, display names as headers; rows match columns', () => {
    const visible = ordersDataset.fields.filter((f) => !f.hidden)
    expect(ordersPreview.columns.map((c) => [c.fieldId, c.label])).toEqual(visible.map((f) => [f.id, f.displayName]))
    expect(ordersPreview.rowCount).toBe(ordersPreview.rows.length)
    for (const row of ordersPreview.rows) expect(row).toHaveLength(ordersPreview.columns.length)
  })
})
