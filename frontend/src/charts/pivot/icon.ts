// Type-picker icon of the pivot table: a grid with a header row and column (inline SVG, no icon library).
import { h, type FunctionalComponent } from 'vue'

export const PivotIcon: FunctionalComponent = () =>
  h('svg', { viewBox: '0 0 24 24', width: '1em', height: '1em', fill: 'none', stroke: 'currentColor', 'stroke-width': 2, 'aria-hidden': 'true' }, [
    h('rect', { x: 3, y: 4, width: 18, height: 16, rx: 1 }),
    h('path', { d: 'M3 9h18M9 4v16' }),
    h('path', { d: 'M13 13h4M13 16.5h4' }),
  ])
