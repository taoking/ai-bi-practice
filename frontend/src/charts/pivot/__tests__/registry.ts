// A registry like the app's plus the pivot table, which the app does not register yet (#440).
import { chartTypes, createChartTypeRegistry } from '../../index'
import { pivotModule } from '../index'

export const withPivot = createChartTypeRegistry()
for (const module of chartTypes.list()) if (module.type !== 'PIVOT') withPivot.register(module)
withPivot.register(pivotModule)
