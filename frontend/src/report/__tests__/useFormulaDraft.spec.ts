// The draft of the formula being edited (#593).
import { describe, expect, it, vi } from 'vitest'
import { ref, shallowRef } from 'vue'
import type { ReportCell, ReportTemplate } from '../../api/types'
import { useFormulaDraft } from '../useFormulaDraft'

const formula = (id: string, row: number, expression: string): ReportCell => ({
  id,
  row,
  column: 1,
  content: { type: 'FORMULA', expression },
})

function setup() {
  const cells = [formula('a', 1, '1 + 1'), formula('b', 2, 'MEDIAN({a})'), formula('c', 3, '1')]
  const text: ReportCell = { id: 't', row: 4, column: 1, content: { type: 'TEXT', text: '' } }
  const template = shallowRef<ReportTemplate>({
    templateVersion: 1,
    rowCount: 4,
    columnCount: 2,
    sources: [],
    cells: [...cells, text],
  })
  const selected = shallowRef<ReportCell>(cells[0])
  const disabled = ref(false)
  const commit = vi.fn()
  const draft = useFormulaDraft({
    template: () => template.value,
    selectedCell: () => selected.value,
    disabled: () => disabled.value,
    commit,
  })
  return { draft, selected, disabled, commit, cells, text }
}

describe('useFormulaDraft', () => {
  it('commits what changed, without the white space around it, and nothing else', () => {
    const { draft, commit } = setup()
    draft.start()
    expect(draft.finish()).toBe(true)
    draft.update(' 1 + 1 ')
    expect(draft.finish()).toBe(true)
    expect(commit).not.toHaveBeenCalled()
    draft.update('=a2 * 2 ')
    expect(draft.finish()).toBe(true)
    expect(commit.mock.calls).toEqual([['{b} * 2']])
    expect(draft.editing.value).toBe(false)
  })

  it('a formula this version cannot read can be looked at and left, but not changed into another one of that kind', () => {
    const { draft, selected, cells, commit } = setup()
    selected.value = cells[1]
    draft.start()
    expect(draft.check.value.error).not.toBeNull()
    expect(draft.finish()).toBe(true)
    draft.update('MEDIAN(A1, 2)')
    expect(draft.finish()).toBe(false)
    expect(draft.editing.value).toBe(true)
    expect(commit).not.toHaveBeenCalled()
  })

  it('shows line breaks as the input has them, and keeps those of a formula that is not changed', () => {
    const { draft, selected, commit } = setup()
    selected.value = formula('d', 1, '{b}\r\n+ ?\r+ "\r\n"')
    expect(draft.text.value).toBe('A2\n+ ?\n+ "\n"')
    expect(draft.check.value.error).toMatchObject({ index: 5, end: 6 })
    draft.start()
    expect(draft.changed.value).toBe(false)
    expect(draft.finish()).toBe(true)
    draft.update('A2\n+ 1')
    draft.update('A2\n+ ?\n+ "\n"') // typed, and back again
    expect(draft.changed.value).toBe(false)
    expect(draft.finish()).toBe(true)
    expect(commit).not.toHaveBeenCalled()
    draft.update('A2\n+ 1')
    expect(draft.finish()).toBe(true)
    expect(commit.mock.calls).toEqual([['{b}\n+ 1']])
  })

  it('never goes to another cell', () => {
    const { draft, selected, cells, commit } = setup()
    draft.update('2 +')
    selected.value = cells[2]
    expect(draft.editing.value).toBe(false)
    expect(draft.text.value).toBe('1')
    expect(draft.finish()).toBe(true)
    expect(commit).not.toHaveBeenCalled()
  })

  it('does not start on other cells, nor while disabled', () => {
    const { draft, selected, disabled, text } = setup()
    disabled.value = true
    draft.update('2')
    expect(draft.editing.value).toBe(false)
    disabled.value = false
    selected.value = text
    draft.start()
    expect(draft.editing.value).toBe(false)
  })
})
