// Type-picker icon of the pie chart: a circle with a slice cut out (inline SVG, no icon library).
import { h, type FunctionalComponent } from 'vue'

export const PieIcon: FunctionalComponent = () =>
  h(
    'svg',
    {
      viewBox: '0 0 24 24',
      width: '1em',
      height: '1em',
      fill: 'none',
      stroke: 'currentColor',
      'stroke-width': 2,
      'aria-hidden': 'true',
    },
    [
      h('path', { d: 'M21.21 15.89A10 10 0 1 1 8 2.83' }),
      h('path', { d: 'M22 12A10 10 0 0 0 12 2v10z' }),
    ],
  )
