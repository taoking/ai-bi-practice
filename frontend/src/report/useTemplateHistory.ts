import { computed, shallowRef } from 'vue'
import type { ReportImportNotice, ReportTemplate } from '../api/types'
import type { CellCoord } from './gridModel'
import type { LinkToReview } from './linkReview'

export interface EditorSnapshot {
  template: ReportTemplate
  selection: CellCoord
  rangeEnd: CellCoord | null
  reviewLinks: LinkToReview[]
  parentResetNotice: string | null
  importNotices: readonly ReportImportNotice[]
}

interface Step {
  before: EditorSnapshot
  after: EditorSnapshot
}

// Both ends matter: moving the selection between two edits isn't a step of its own.
export function useTemplateHistory() {
  const past = shallowRef<Step[]>([])
  const future = shallowRef<Step[]>([])
  let typing = false

  function endTyping() {
    typing = false
  }

  function record(before: EditorSnapshot, after: EditorSnapshot, textInput = false) {
    if (before.template === after.template || JSON.stringify(before.template) === JSON.stringify(after.template)) return
    const previous = past.value.at(-1)
    const merge = textInput && typing && previous && previous.after.template === before.template
    const start = merge ? previous.before : before
    const kept = merge ? past.value.slice(0, -1) : past.value.slice(-49)
    if (merge && JSON.stringify(start.template) === JSON.stringify(after.template)) {
      past.value = kept
      endTyping()
      return
    }
    past.value = [...kept, { before: start, after }]
    future.value = []
    typing = textInput
  }

  function move(direction: 'undo' | 'redo'): EditorSnapshot | undefined {
    endTyping()
    const [from, to] = direction === 'undo' ? [past, future] : [future, past]
    const step = from.value.at(-1)
    if (!step) return
    from.value = from.value.slice(0, -1)
    to.value = [...to.value, step]
    return direction === 'undo' ? step.before : step.after
  }

  function clear() {
    endTyping()
    past.value = []
    future.value = []
  }

  return {
    canUndo: computed(() => past.value.length > 0),
    canRedo: computed(() => future.value.length > 0),
    record, move, clear, endTyping,
  }
}
