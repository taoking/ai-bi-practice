import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { nextTick } from 'vue'
import { mount } from '@vue/test-utils'
import { MariaSQL } from '@codemirror/lang-sql'
import type { EditorView } from 'codemirror'
import SqlEditor from '../SqlEditor.vue'

// CodeMirror 6 measures text ranges during layout; jsdom omits Range client rect APIs.
beforeAll(() => {
  const emptyRect = () =>
    ({ top: 0, left: 0, right: 0, bottom: 0, width: 0, height: 0, x: 0, y: 0, toJSON: () => ({}) }) as DOMRect
  if (typeof Range !== 'undefined') {
    if (!Range.prototype.getBoundingClientRect) {
      Range.prototype.getBoundingClientRect = emptyRect
    }
    if (!Range.prototype.getClientRects) {
      Range.prototype.getClientRects = () => ({ length: 0, item: () => null, [Symbol.iterator]: [][Symbol.iterator] }) as unknown as DOMRectList
    }
  }
})

interface SqlEditorExposed {
  insertText: (snippet: string) => void
  focus: () => void
  getSelection: () => { from: number; to: number }
  setSelection: (anchor: number, head?: number) => void
  setErrorLine: (line: number | null) => void
  getView: () => EditorView | null
}

beforeEach(() => {
  document.body.innerHTML = ''
})

describe('SqlEditor (CodeMirror 6, US-34)', () => {
  it('mounts CodeMirror 6, syncs v-model both ways, and destroys EditorView on unmount', async () => {
    const wrapper = mount(SqlEditor, {
      props: { modelValue: 'SELECT 1' },
      attachTo: document.body,
    })
    const vm = wrapper.vm as unknown as SqlEditorExposed
    const view = vm.getView()
    expect(view).not.toBeNull()
    expect(view!.state.doc.toString()).toBe('SELECT 1')
    expect(wrapper.find('.cm-editor').exists()).toBe(true)

    // User edits inside CodeMirror → emits update:modelValue.
    view!.dispatch({ changes: { from: 8, to: 8, insert: ' AS a' } })
    await nextTick()
    expect(wrapper.emitted('update:modelValue')?.at(-1)).toEqual(['SELECT 1 AS a'])

    // External prop update → updates CodeMirror document without looping.
    await wrapper.setProps({ modelValue: 'SELECT 2' })
    expect(view!.state.doc.toString()).toBe('SELECT 2')

    const destroySpy = vi.spyOn(view!, 'destroy')
    wrapper.unmount()
    expect(destroySpy).toHaveBeenCalledTimes(1)
    expect(vm.getView()).toBeNull()
  })

  it('switches PostgreSQL / MySQL / MariaDB dialect via Compartment without losing content or selection', async () => {
    const sql = 'SELECT unit_price\nFROM sample.products'
    const wrapper = mount(SqlEditor, {
      props: { modelValue: sql, dialect: 'POSTGRESQL' },
      attachTo: document.body,
    })
    const vm = wrapper.vm as unknown as SqlEditorExposed
    vm.setSelection(7, 17)
    expect(wrapper.get('[data-testid="sql-editor"]').attributes('data-dialect')).toBe('POSTGRESQL')

    await wrapper.setProps({ dialect: 'MYSQL' })
    expect(wrapper.get('[data-testid="sql-editor"]').attributes('data-dialect')).toBe('MYSQL')
    expect(vm.getView()!.state.doc.toString()).toBe(sql)
    expect(vm.getSelection()).toEqual({ from: 7, to: 17 })

    await wrapper.setProps({ dialect: 'MARIADB' })
    expect(MariaSQL.language.isActiveAt(vm.getView()!.state, 0)).toBe(true)
    expect(vm.getView()!.state.doc.toString()).toBe(sql)
    expect(vm.getSelection()).toEqual({ from: 7, to: 17 })

    wrapper.unmount()
  })

  it('inserts snippets at the current cursor with smart spacing and advances selection', async () => {
    const wrapper = mount(SqlEditor, {
      props: { modelValue: 'SELECT FROM sample.products' },
      attachTo: document.body,
    })
    const vm = wrapper.vm as unknown as SqlEditorExposed
    vm.setSelection(7)
    vm.insertText('unit_price')
    await nextTick()

    expect(vm.getView()!.state.doc.toString()).toBe('SELECT unit_price FROM sample.products')
    expect(wrapper.emitted('update:modelValue')?.at(-1)).toEqual(['SELECT unit_price FROM sample.products'])
    expect(vm.getSelection()).toEqual({ from: 18, to: 18 })

    wrapper.unmount()
  })

  it('triggers run on Ctrl/Cmd + Enter without modifying document text', async () => {
    const wrapper = mount(SqlEditor, {
      props: { modelValue: 'SELECT 1' },
      attachTo: document.body,
    })
    const vm = wrapper.vm as unknown as SqlEditorExposed
    const content = wrapper.get('.cm-content')

    await content.trigger('keydown', { key: 'Enter', ctrlKey: true })
    await content.trigger('keydown', { key: 'Enter', metaKey: true })
    expect(wrapper.emitted('run')?.length).toBeGreaterThanOrEqual(1)
    expect(vm.getView()!.state.doc.toString()).toBe('SELECT 1')

    // Disabled suppresses run.
    const countBefore = wrapper.emitted('run')?.length ?? 0
    await wrapper.setProps({ disabled: true })
    await content.trigger('keydown', { key: 'Enter', ctrlKey: true })
    expect(wrapper.emitted('run')?.length ?? 0).toBe(countBefore)

    wrapper.unmount()
  })

  it('highlights the error line with Decoration.line and clears highlight upon editing', async () => {
    const sql = 'SELECT\n  bad_col\nFROM sample.products'
    const wrapper = mount(SqlEditor, {
      props: { modelValue: sql, errorLine: 2 },
      attachTo: document.body,
    })
    const vm = wrapper.vm as unknown as SqlEditorExposed
    await nextTick()

    expect(wrapper.get('[data-testid="sql-editor"]').attributes('data-error-line')).toBe('2')
    const highlighted = wrapper.findAll('.cm-sql-error-line')
    expect(highlighted).toHaveLength(1)
    expect(highlighted[0].text()).toContain('bad_col')

    // Editing the SQL document clears the stale error highlight and notifies parent.
    vm.getView()!.dispatch({ changes: { from: 9, to: 16, insert: 'unit_price' } })
    await nextTick()

    expect(wrapper.findAll('.cm-sql-error-line')).toHaveLength(0)
    expect(wrapper.get('[data-testid="sql-editor"]').attributes('data-error-line')).toBe('')
    expect(wrapper.emitted('clear-error')).toHaveLength(1)

    // Out-of-range errorLine clamps to the last line safely.
    await wrapper.setProps({ errorLine: 99, errorRevision: 1 })
    await nextTick()
    expect(wrapper.get('[data-testid="sql-editor"]').attributes('data-error-line')).toBe('3')
    expect(wrapper.findAll('.cm-sql-error-line')).toHaveLength(1)

    wrapper.unmount()
  })

  it('does not insert text when readonly', async () => {
    const wrapper = mount(SqlEditor, {
      props: { modelValue: 'SELECT 1', readonly: true },
      attachTo: document.body,
    })
    const vm = wrapper.vm as unknown as SqlEditorExposed
    vm.insertText('col')
    await nextTick()
    expect(vm.getView()!.state.doc.toString()).toBe('SELECT 1')
    wrapper.unmount()
  })
})
