// The formula being edited in the designer (#593, 架构 §3.7). It is a draft of its own until it is finished: what is
// typed has places like `C4` in it, and one that cannot be read has nothing to store. While there is a draft,
// clicking a cell of the grid inserts it instead of selecting it.
import { computed, shallowRef, watch } from 'vue'
import type { ReportCell, ReportTemplate } from '../api/types'
import { checkFormulaInput, toFormulaDisplay } from './formula/input'
import { formulaOf } from './gridModel'

export interface FormulaDraftOptions {
  template: () => ReportTemplate
  selectedCell: () => ReportCell | undefined
  disabled: () => boolean
  /** Puts the finished formula into the template. */
  commit: (expression: string) => void
}

export function useFormulaDraft(options: FormulaDraftOptions) {
  const draft = shallowRef<string | null>(null)
  const expression = computed(() => formulaOf(options.selectedCell()))
  /**
   * With the line breaks a `<textarea>` has, `\n` only: the caret is counted in its text. The API takes others too;
   * they stay as they are until the formula is changed.
   */
  const shown = computed(() =>
    toFormulaDisplay(options.template(), expression.value ?? '').replace(/\r\n?/g, '\n'),
  )

  const text = computed(() => draft.value ?? shown.value)
  const editing = computed(() => draft.value !== null)
  const changed = computed(() => draft.value !== null && draft.value !== shown.value)
  const check = computed(() => checkFormulaInput(options.template(), text.value))
  /** The draft can neither be finished nor left; everything else has to wait. */
  const blocked = computed(() => changed.value && check.value.expression === null)

  // Another cell, or none of this kind any more. At once: a new draft may start right after it.
  watch(
    () => [options.selectedCell()?.id, expression.value === undefined],
    () => {
      draft.value = null
    },
    { flush: 'sync' },
  )

  function start(): void {
    if (draft.value === null && !options.disabled() && expression.value !== undefined) draft.value = shown.value
  }

  function update(value: string): void {
    start()
    if (draft.value !== null) draft.value = value
  }

  function cancel(): void {
    draft.value = null
  }

  /** `false`: it cannot be stored like this, and stays. An unchanged one is left as it is, right or wrong. */
  function finish(): boolean {
    if (draft.value === null) return true
    if (blocked.value) return false
    const next = changed.value ? check.value.expression : null
    draft.value = null
    if (next !== null && next !== expression.value) options.commit(next)
    return true
  }

  return { text, editing, changed, check, blocked, start, update, cancel, finish }
}
