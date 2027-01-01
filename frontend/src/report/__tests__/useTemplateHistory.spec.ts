import { expect, it } from 'vitest'
import type { ReportTemplate } from '../../api/types'
import { createEmptyTemplate, insertRowAbove, setTextCell, type GridMutationResult } from '../gridModel'
import { mergeCells } from '../mergeOps'
import { updatePage } from '../pageOps'
import { addParameter } from '../parameterOps'
import { setSourceLink } from '../sourceLinks'
import { setColumnWidth, updateCellStyle } from '../styleOps'
import { addSource } from '../templateOps'
import { useTemplateHistory } from '../useTemplateHistory'

const selection = { row: 1, column: 1 }
const snapshot = (template: ReportTemplate) => ({
  template, selection, rangeEnd: null, reviewLinks: [], parentResetNotice: null, importNotices: [],
})

const mutations: Record<string, (t: ReportTemplate) => GridMutationResult> = {
  cell: (t) => setTextCell(t, { row: 2, column: 2 }, 'test'),
  source: (t) => addSource(t, { datasetId: 3, name: 'other' }, selection),
  parameter: (t) => addParameter(t, selection),
  link: (t) => setSourceLink(t, 'b', 'g', 1, selection),
  style: (t) => updateCellStyle(t, selection, { align: 'RIGHT' }),
  merge: (t) => mergeCells(t, { left: 1, top: 1, bottom: 2, right: 2 }),
  width: (t) => setColumnWidth(t, 1, 2, 100, selection),
  page: (t) => updatePage(t, { paper: 'A3' }, selection),
  row: (t) => insertRowAbove(t, 1, selection),
}

it.each(Object.keys(mutations))('undo and redo exactly restore the template and selection for %s', (key) => {
  const t = createEmptyTemplate()
  t.sources = ['a', 'b'].map((id) => ({ id, name: id, datasetId: 1, filters: [] }))
  t.cells = [{ id: 'g', ...selection, expand: 'DOWN', content: { type: 'GROUP', sourceId: 'a', fieldId: 1 } }]
  const before = { ...snapshot(t), rangeEnd: { row: 2, column: 2 } }
  const original = structuredClone(before)
  const result = mutations[key](t)
  const after = { ...snapshot(result.template), selection: result.selection }
  expect(after.template).not.toEqual(original.template)
  const history = useTemplateHistory()
  history.record(before, after)
  expect(history.move('undo')).toEqual(original)
  expect(history.move('redo')).toEqual(after)
})

it('limits history to 50 steps, drops redo on branching and clears both directions on reload', () => {
  const history = useTemplateHistory()
  const step = (rowCount: number) => snapshot(createEmptyTemplate(rowCount, 2))
  for (let i = 1; i <= 51; i++) history.record(step(i), step(i + 1))
  for (let i = 51; i >= 2; i--) expect(history.move('undo')).toEqual(step(i))
  expect(history.canUndo.value).toBe(false)
  expect(history.move('redo')).toEqual(step(3))
  history.record(step(3), step(6))
  expect(history.canRedo.value).toBe(false)
  history.move('undo')
  history.clear()
  expect(history.move('redo')).toBeUndefined()
  expect(history.move('undo')).toBeUndefined()
})
