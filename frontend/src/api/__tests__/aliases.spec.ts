// Guards types.ts against drift: when openapi.yaml gains a schema and `npm run gen:api`
// is run, this fails until the matching alias is added (PR #50 review).
import { describe, expect, it } from 'vitest'
import schemaSource from '../generated/schema.d.ts?raw'
import typesSource from '../types.ts?raw'

/** Keys of `components.schemas` in the generated file (8-space indented members). */
function generatedSchemaNames(src: string): string[] {
  const lines = src.split('\n')
  const start = lines.findIndex((l) => l === '    schemas: {')
  if (start < 0) throw new Error('components.schemas not found in schema.d.ts')
  const names: string[] = []
  for (const line of lines.slice(start + 1)) {
    if (/^ {4}\S/.test(line)) break // end of the schemas block
    const m = /^ {8}"?([A-Za-z_$][\w$]*)"?\??: /.exec(line)
    if (m) names.push(m[1])
  }
  return names
}

/** `export type X = Schemas['Y']` aliases in types.ts, keyed by schema name. */
function aliasedSchemaNames(src: string): string[] {
  return [...src.matchAll(/^export type \w+ = Schemas\['(\w+)'\]$/gm)].map((m) => m[1])
}

describe('api/types.ts aliases', () => {
  const schemas = generatedSchemaNames(schemaSource)
  const aliased = aliasedSchemaNames(typesSource)

  it('parses a plausible number of schemas', () => {
    // Sanity check on the parser itself: the contract has well over 100 schemas.
    expect(schemas.length).toBeGreaterThan(100)
    expect(schemas).toContain('ErrorBody')
    expect(schemas).toContain('DashboardChartDataRequest')
  })

  it('cover every generated schema', () => {
    const missing = schemas.filter((name) => !aliased.includes(name))
    expect(missing, 'add `export type X = Schemas[\'X\']` to src/api/types.ts').toEqual([])
  })

  it('do not alias the same schema twice', () => {
    const dupes = aliased.filter((name, i) => aliased.indexOf(name) !== i)
    expect(dupes).toEqual([])
  })
})
