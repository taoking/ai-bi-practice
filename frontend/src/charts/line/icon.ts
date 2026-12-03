// Type-picker icon of the line chart: a polyline over an axis (inline SVG, no icon library).
import { h, type FunctionalComponent } from 'vue'

export const LineIcon: FunctionalComponent = () =>
  h('svg', { viewBox: '0 0 24 24', width: '1em', height: '1em', fill: 'none', stroke: 'currentColor', 'stroke-width': 2, 'aria-hidden': 'true' }, [
    h('path', { d: 'M3 20h18' }),
    h('path', { d: 'M4 16l5-6 4 3 7-8', 'stroke-linejoin': 'round', 'stroke-linecap': 'round' }),
  ])
