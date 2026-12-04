// Type-picker icon of the KPI card: a card with a big number line (inline SVG, no icon library).
import { h, type FunctionalComponent } from 'vue'

export const KpiIcon: FunctionalComponent = () =>
  h('svg', { viewBox: '0 0 24 24', width: '1em', height: '1em', fill: 'none', stroke: 'currentColor', 'stroke-width': 2, 'aria-hidden': 'true' }, [
    h('rect', { x: 3, y: 4, width: 18, height: 16, rx: 2 }),
    h('path', { d: 'M7 9h4M7 15h10', 'stroke-linecap': 'round' }),
  ])
