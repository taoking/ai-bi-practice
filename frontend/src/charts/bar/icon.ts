// Type-picker icon of the bar chart: three bars (inline SVG, no icon library).
import { h, type FunctionalComponent } from 'vue'

export const BarIcon: FunctionalComponent = () =>
  h('svg', { viewBox: '0 0 24 24', width: '1em', height: '1em', fill: 'none', stroke: 'currentColor', 'stroke-width': 2, 'aria-hidden': 'true' }, [
    h('path', { d: 'M3 20h18' }),
    h('rect', { x: 5, y: 11, width: 3, height: 9 }),
    h('rect', { x: 10.5, y: 5, width: 3, height: 15 }),
    h('rect', { x: 16, y: 8, width: 3, height: 12 }),
  ])
