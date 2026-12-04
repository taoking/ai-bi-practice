import { describe, expect, it } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import type { ChartRenderOutput } from '../../../charts/index'
import KpiCard from '../KpiCard.vue'

type KpiOutput = Extract<ChartRenderOutput, { kind: 'kpi' }>

const output = (o: Partial<KpiOutput> = {}): KpiOutput => ({ kind: 'kpi', label: '金额（求和）', value: 86543.21, dataType: 'DECIMAL', ...o })

function mountCard(o: Partial<KpiOutput> = {}) {
  return mount(KpiCard, { props: { output: output(o) } })
}
const text = (w: ReturnType<typeof mountCard>, id: string) => w.get(`[data-testid="${id}"]`).text()

describe('KpiCard (US-45)', () => {
  it('shows the label and the value, numbers with at most two decimals', () => {
    const w = mountCard({ value: 1234.5678 })
    expect(w.text()).toContain('金额（求和）')
    expect(text(w, 'kpi-value')).toBe('1234.57')
    expect(w.find('[data-testid="kpi-target"]').exists()).toBe(false)
  })

  it('with a target: target and rate as a percent with one decimal', () => {
    const w = mountCard({ target: 100000, rate: 0.8654321 })
    expect(text(w, 'kpi-target')).toBe('100000')
    expect(text(w, 'kpi-rate')).toBe('86.5%')
  })

  it('"—" for no value and for a rate that cannot be computed', () => {
    const w = mountCard({ value: null, target: 0, rate: null })
    expect(text(w, 'kpi-value')).toBe('—')
    expect(text(w, 'kpi-target')).toBe('0')
    expect(text(w, 'kpi-rate')).toBe('—')
  })

  it('a date value is shown as a date', () => {
    expect(text(mountCard({ value: '2026-01-01T08:30:00', dataType: 'DATETIME' }), 'kpi-value')).toBe('2026-01-01 08:30:00')
  })

  it('shows the label as text, never as HTML', () => {
    const w = mountCard({ label: '<b>金额</b>' })
    expect(w.find('b').exists()).toBe(false)
    expect(w.text()).toContain('<b>金额</b>')
  })

  it('emits `rendered` when mounted and again for every new output, same numbers included (PR #120)', async () => {
    const w = mountCard()
    await flushPromises()
    expect(w.emitted('rendered')).toHaveLength(1)
    await w.setProps({ output: output({ value: 1 }) })
    await flushPromises()
    expect(w.emitted('rendered')).toHaveLength(2)
    await w.setProps({ output: output({ value: 1 }) })
    await flushPromises()
    expect(w.emitted('rendered')).toHaveLength(3)
  })
})
