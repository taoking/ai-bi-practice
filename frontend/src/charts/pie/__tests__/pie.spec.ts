// @vitest-environment node
// Node, not jsdom: the ECharts instance below renders server-side SVG, and in jsdom it would look
// for a canvas to measure text with (none there).
import { afterEach, describe, expect, it } from 'vitest'
import * as echarts from 'echarts'
import type { EChartsOption, PieSeriesOption, TooltipComponentOption } from 'echarts'
import type { PieChartSpec, QueryResult } from '../../../api/types'
import { pieRegionQuantity } from '../../../test/fixtures/queryResults'
import { chartTypes } from '../../index'
import type { ChartRenderOutput } from '../../types'
import { pieModule } from '../index'
import { PIE_NEGATIVE_VALUE_MESSAGE } from '../render'

const spec: PieChartSpec = {
  specVersion: 1,
  datasetId: 1,
  chartType: 'PIE',
  dimensions: [{ fieldId: 101 }],
  measures: [{ fieldId: 105, aggregation: 'SUM' }],
  limit: 50,
  options: { donut: false, showPercent: true },
}

function option(output: ChartRenderOutput): EChartsOption {
  if (output.kind !== 'echarts') throw new Error(`expected echarts, got ${output.kind}`)
  return output.option
}
const series = (o: EChartsOption) => o.series as PieSeriesOption[]

let chart: echarts.ECharts | undefined
function draw(o: EChartsOption, width = 600, height = 400): echarts.ECharts {
  chart = echarts.init(null, null, { renderer: 'svg', ssr: true, width, height })
  chart.setOption(o)
  return chart
}
afterEach(() => {
  chart?.dispose()
  chart = undefined
})

describe('pie module (US-46)', () => {
  it('is registered under PIE, after KPI in the type picker', () => {
    expect(chartTypes.get('PIE')).toBe(pieModule)
    expect(chartTypes.list().map((m) => m.type)).toEqual(['BAR', 'LINE', 'TABLE', 'KPI', 'PIE', 'PIVOT'])
    expect(pieModule.label).toBe('饼图')
    expect(pieModule.defaultOptions()).toEqual({ donut: false, showPercent: true })
  })

  it('各区域数量占比: draws one slice per region through an ECharts instance', () => {
    const instance = draw(option(pieModule.render(spec, pieRegionQuantity)))
    const drawn = instance.getOption() as EChartsOption
    const [only] = drawn.series as PieSeriesOption[]
    expect(drawn.series as PieSeriesOption[]).toHaveLength(1)
    expect(only.type).toBe('pie')
    expect(only.name).toBe('数量（求和）')
    expect(only.radius).toBe('70%')
    expect(only.data).toEqual([
      { name: '华东', value: 520 },
      { name: '华北', value: 310 },
      { name: '华南', value: 160 },
      { name: '—', value: 10 },
    ])
  })

  it('render snapshot', () => {
    expect(pieModule.render(spec, pieRegionQuantity)).toMatchSnapshot()
  })

  it('orders slices by measure descending (null values last)', () => {
    const unsorted: QueryResult = {
      ...pieRegionQuantity,
      rows: [
        ['华南', 160],
        [null, null],
        ['华东', 520],
        ['华北', 310],
        ['西北', 0],
      ],
      rowCount: 5,
    }
    const o = option(pieModule.render(spec, unsorted))
    expect(series(o)[0].data).toEqual([
      { name: '华东', value: 520 },
      { name: '华北', value: 310 },
      { name: '华南', value: 160 },
      { name: '西北', value: 0 },
      { name: '—' },
    ])
  })

  it('supports donut mode and showPercent toggle', () => {
    const donut = option(pieModule.render({ ...spec, options: { donut: true, showPercent: false } }, pieRegionQuantity))
    const [only] = series(donut)
    expect(only.label).toMatchObject({ show: false })
    expect(only.labelLine).toMatchObject({ show: false })

    const drawn = draw(donut).getOption() as EChartsOption
    expect((drawn.series as PieSeriesOption[])[0].radius).toEqual(['35%', '70%'])
  })

  it('wraps outside labels instead of truncating them (#213)', () => {
    const [only] = series(option(pieModule.render(spec, pieRegionQuantity)))
    expect(only.avoidLabelOverlap).toBe(true)
    expect(only.label).toMatchObject({ show: true, overflow: 'break' })
    expect(only.labelLine).toMatchObject({ show: true, length: 8, length2: 8 })
  })

  // #213: 5 regions in a half-width dashboard card (~400 x 380 px) used to render "华..." / "...".
  const fiveRegions: QueryResult = {
    ...pieRegionQuantity,
    rows: [
      ['华东', 3021],
      ['华北', 2445],
      ['华南', 2098],
      ['华中', 1404],
      ['西部', 1032],
    ],
    rowCount: 5,
  }
  const labelTexts = (svg: string) =>
    [...svg.matchAll(/<text[^>]*>([^<]*)<\/text>/g)].map((m) => m[1]).filter((t) => /%|\.\.\./.test(t))

  it.each([
    { kind: 'pie', donut: false, narrow: '55%', wide: '70%' },
    { kind: 'donut', donut: true, narrow: ['35%', '55%'], wide: ['35%', '70%'] },
  ])('switches $kind radius in both directions on resize (#217)', ({ donut, narrow, wide }) => {
    const o = option(pieModule.render({ ...spec, options: { donut, showPercent: true } }, fiveRegions))
    const instance = draw(o, 396, 380)
    const radius = () => (instance.getOption().series as PieSeriesOption[])[0].radius
    expect(radius()).toEqual(narrow)
    instance.resize({ width: 600, height: 380 })
    expect(radius()).toEqual(wide)
    instance.resize({ width: 599, height: 380 })
    expect(radius()).toEqual(narrow)
    instance.resize({ width: 396, height: 380 })
    expect(labelTexts(instance.renderToSVGString())).toEqual([
      '华东 30.21%', '华北 24.45%', '华南 20.98%', '华中 14.04%', '西部 10.32%',
    ])
  })

  it.each([
    { kind: 'pie', donut: false, width: 396 },
    { kind: 'donut', donut: true, width: 396 },
    { kind: 'pie', donut: false, width: 460 },
  ])('keeps all 5 $kind labels whole in a $width px wide card (#213)', ({ donut, width }) => {
    const o = option(pieModule.render({ ...spec, options: { donut, showPercent: true } }, fiveRegions))
    const texts = labelTexts(draw(o, width, 380).renderToSVGString())
    expect(texts).toEqual(['华东 30.21%', '华北 24.45%', '华南 20.98%', '华中 14.04%', '西部 10.32%'])
  })

  it('wraps rather than truncates labels in a narrow card (#213)', () => {
    const o = option(pieModule.render(spec, fiveRegions))
    const texts = labelTexts(draw(o, 300, 380).renderToSVGString())
    expect(texts.some((t) => t.includes('...'))).toBe(false)
    expect(texts.join('')).toContain('30.21%')
  })

  it('returns an error output when any measure value is negative (US-46)', () => {
    const withNegative: QueryResult = {
      ...pieRegionQuantity,
      rows: [
        ['华东', 520],
        ['华北', -1],
      ],
      rowCount: 2,
    }
    expect(pieModule.render(spec, withNegative)).toEqual({
      kind: 'error',
      message: PIE_NEGATIVE_VALUE_MESSAGE,
    })
  })

  it('allows zero measure values without error', () => {
    const withZero: QueryResult = {
      ...pieRegionQuantity,
      rows: [
        ['华东', 0],
        ['华北', 100],
      ],
      rowCount: 2,
    }
    const output = pieModule.render(spec, withZero)
    expect(output.kind).toBe('echarts')
    expect(series(option(output))[0].data).toEqual([
      { name: '华北', value: 100 },
      { name: '华东', value: 0 },
    ])
  })

  it('places legend at the top (ECharts 6)', () => {
    const o = option(pieModule.render(spec, pieRegionQuantity))
    expect(o.legend).toMatchObject({ show: true, top: 0 })
  })

  it('escapes database values in the HTML tooltip', () => {
    const o = option(pieModule.render(spec, pieRegionQuantity))
    const tooltip = (o.tooltip as TooltipComponentOption).formatter as (p: unknown) => string
    const html = tooltip({
      seriesName: '<b>金额</b>',
      name: '<img src=x onerror=alert(1)> & 华东',
      value: 120.5,
      percent: 42.35,
      marker: '<span class="dot"></span>',
    })
    expect(html).toBe('&lt;b&gt;金额&lt;/b&gt;<br/><span class="dot"></span>&lt;img src=x onerror=alert(1)&gt; &amp; 华东：120.5 (42.35%)')
  })

  it('keeps dimension values as plain text in slice labels (#216)', () => {
    const o = option(pieModule.render(spec, pieRegionQuantity))
    const label = series(o)[0].label?.formatter as (p: unknown) => string
    expect(label({ name: '<华东> & 华南', percent: 25 })).toBe('<华东> & 华南 25%')
    expect(label({ name: '<华东> & 华南', percent: undefined })).toBe('<华东> & 华南')
  })

  it('throws on a result without a dimension or measure column', () => {
    const missingMeasure: QueryResult = {
      ...pieRegionQuantity,
      columns: [pieRegionQuantity.columns[0]],
      rows: [['华东']],
      rowCount: 1,
    }
    expect(() => pieModule.render(spec, missingMeasure)).toThrow()
  })

  it('is pure: same input, same output, input untouched', () => {
    const before = structuredClone(pieRegionQuantity)
    expect(JSON.stringify(pieModule.render(spec, pieRegionQuantity))).toBe(
      JSON.stringify(pieModule.render(spec, pieRegionQuantity)),
    )
    expect(pieRegionQuantity).toEqual(before)
  })
})
