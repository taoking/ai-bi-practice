// Every registered module's drop zones (`channels`) match the contract's channel table
// (spec/rules.ts: `CHANNEL_LIMITS`, `TABLE_CHANNEL_LIMITS` per mode), so the editor never allows a
// count the backend rejects (PR #106 review). New modules are covered once registered.
import { describe, expect, it } from 'vitest'
import type { ChartType } from '../../api/types'
import { CHANNEL_LIMITS, TABLE_CHANNEL_LIMITS, TABLE_MODES, type ChannelLimits } from '../../spec/rules'
import { chartTypes, type AnyChartTypeModule, type ChannelDef } from '../index'
import { pivotModule } from '../pivot'

/** Limits of the zones shown, as `{ key: { min, max } }`; channels that must stay empty are left out. */
function shown(limits: ChannelLimits): ChannelLimits {
  return Object.fromEntries(Object.entries(limits).filter(([, range]) => range.max > 0))
}

function asLimits(channels: readonly ChannelDef[]): ChannelLimits {
  return Object.fromEntries(channels.map((c) => [c.key, { min: c.min, max: c.max }]))
}

// The pivot module is written but not registered yet (#440).
const modules = [...chartTypes.list(), pivotModule].map((m) => [m.type, m] as [ChartType, AnyChartTypeModule])

describe('chart type modules: channels vs. the contract', () => {
  it('has the Sprint 2 modules registered so far', () => {
    expect(modules.map(([type]) => type)).toContain('TABLE')
  })

  it('does not offer PIVOT until its module is ready (#434)', () => {
    expect(chartTypes.has('PIVOT')).toBe(false)
  })

  it.each(modules)('%s: one zone per channel key', (_type, m) => {
    const keys = m.channels.map((c) => c.key)
    expect(new Set(keys).size).toBe(keys.length)
  })

  it.each(modules)('%s: zone counts equal the channel table', (type, m) => {
    if (type === 'TABLE') {
      for (const mode of TABLE_MODES) {
        const inMode = m.channels.filter((c) => !c.modes || c.modes.includes(mode))
        expect(asLimits(inMode), mode).toEqual(shown(TABLE_CHANNEL_LIMITS[mode]))
      }
    } else {
      expect(m.channels.every((c) => !c.modes)).toBe(true)
      expect(asLimits(m.channels)).toEqual(shown(CHANNEL_LIMITS[type]))
    }
  })
})
