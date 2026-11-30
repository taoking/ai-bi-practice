// Query results matching docs/03-设计/spec-samples (dataset 1 in dataset-fixture.json).
// Specs themselves are not copied here: tests read them from spec-samples directly.
import type { QueryResult } from '../../api/types'

/** Result for spec-samples/valid/bar-region-amount.json: SUM(amount) by region. */
export const barRegionAmount = {
  columns: [
    { key: 'd0', kind: 'DIMENSION', fieldId: 101, label: '区域', dataType: 'STRING' },
    {
      key: 'm0',
      kind: 'MEASURE',
      fieldId: 104,
      label: '金额',
      dataType: 'DECIMAL',
      aggregation: 'SUM',
    },
  ],
  rows: [
    ['华东', 12890.5],
    ['华北', 9800],
    ['华南', 7650.25],
    [null, 120],
  ],
  rowCount: 4,
  truncated: false,
  limit: 1000,
} satisfies QueryResult

/** An empty result (no rows), e.g. a filter that matches nothing. */
export const emptyResult = {
  columns: [
    { key: 'd0', kind: 'DIMENSION', fieldId: 101, label: '区域', dataType: 'STRING' },
    {
      key: 'm0',
      kind: 'MEASURE',
      fieldId: 104,
      label: '金额',
      dataType: 'DECIMAL',
      aggregation: 'SUM',
    },
  ],
  rows: [],
  rowCount: 0,
  truncated: false,
  limit: 1000,
} satisfies QueryResult
