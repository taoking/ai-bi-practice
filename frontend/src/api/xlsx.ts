import type { operations } from './types'

type ExportOperation = 'exportReport' | 'exportChart' | 'exportDashboardChart'

export const XLSX_MEDIA_TYPE: keyof operations[ExportOperation]['responses'][200]['content'] =
  'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet'
