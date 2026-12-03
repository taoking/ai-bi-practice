// Type-picker icon of the table: a grid (inline SVG, no icon library).
import { h, type FunctionalComponent } from 'vue'

export const TableIcon: FunctionalComponent = () =>
  h('svg', { viewBox: '0 0 24 24', width: '1em', height: '1em', fill: 'none', stroke: 'currentColor', 'stroke-width': 2, 'aria-hidden': 'true' }, [
    h('rect', { x: 3, y: 4, width: 18, height: 16, rx: 1 }),
    h('path', { d: 'M3 9h18M3 14.5h18M9 4v16M15 4v16' }),
  ])
