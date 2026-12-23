// Every registered module's style options (what the editor's config panel shows, US-50) cover
// exactly the type's `options` in the contract (spec/rules.ts `SPEC_SHAPES`), with controls that can
// only produce values the contract allows (R2), and defaults the controls can show.
import { describe, expect, it } from 'vitest'
import type { ChartType } from '../../api/types'
import { SPEC_SHAPES } from '../../spec/rules'
import { chartTypes, type AnyChartTypeModule } from '../index'
import { pivotModule } from '../pivot'

// The pivot module is written but not registered yet (#440).
const modules = [...chartTypes.list(), pivotModule].map((m) => [m.type, m] as [ChartType, AnyChartTypeModule])

describe('chart type modules: style options vs. the contract', () => {
  it.each(modules)('%s: one control per option of the contract', (type, m) => {
    const keys = m.styleOptions.map((o) => o.key)
    expect(new Set(keys).size).toBe(keys.length)
    expect([...keys].sort()).toEqual(Object.keys(SPEC_SHAPES[type].options).sort())
  })

  it.each(modules)('%s: controls only produce allowed values', (type, m) => {
    for (const o of m.styleOptions) {
      const rule = SPEC_SHAPES[type].options[o.key]
      if (o.control === 'switch') expect(rule, o.key).toEqual({ kind: 'boolean' })
      else if (o.control === 'number') expect(rule, o.key).toEqual({ kind: 'numberOrNull' })
      else if (rule.kind === 'enum') expect([...rule.values].sort(), o.key).toEqual(o.choices.map((c) => c.value).sort())
      else {
        expect(rule, o.key).toEqual({ kind: 'boolean' })
        expect(o.choices.map((c) => c.value).sort(), o.key).toEqual([false, true])
      }
    }
  })

  it.each(modules)('%s: every default is one the control can show', (_type, m) => {
    const defaults = m.defaultOptions() as Record<string, unknown>
    for (const o of m.styleOptions) {
      const value = defaults[o.key]
      if (o.control === 'switch') expect(typeof value, o.key).toBe('boolean')
      else if (o.control === 'number') expect(value === null || typeof value === 'number', o.key).toBe(true)
      else expect(o.choices.map((c) => c.value), o.key).toContain(value)
    }
  })

  it.each(modules)('%s: "shown when" points at another option of the type', (_type, m) => {
    const keys = m.styleOptions.map((o) => o.key)
    for (const o of m.styleOptions) {
      if (o.shownWhen) expect(keys.filter((k) => k !== o.key)).toContain(o.shownWhen.key)
    }
  })
})
