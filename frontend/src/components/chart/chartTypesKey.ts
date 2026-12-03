// Lets a test (or a preview with its own modules) hand ChartContainer another registry; the app
// uses the default one from charts/index.ts.
import type { InjectionKey } from 'vue'
import type { ChartTypeRegistry } from '../../charts/index'

export const chartTypesKey: InjectionKey<ChartTypeRegistry> = Symbol('chartTypes')
