// Empty, no match and failed are told apart (#522).
import { beforeEach, describe, expect, it } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import type { Role } from '../../api/types'
import { useAuthStore } from '../../stores/auth'
import { currentUsers } from '../../test/fixtures/users'
import { PICKER_LOAD_FAILED, usePickerState } from '../usePickerState'

function picker(role: Role = 'EDITOR') {
  useAuthStore().user = { ...currentUsers[role] }
  return usePickerState('数据集')
}

beforeEach(() => setActivePinia(createPinia()))

describe('usePickerState', () => {
  it('nothing listed: the note is for EDITOR only', () => {
    for (const [role, shown] of [['EDITOR', true], ['ADMIN', false]] as const) {
      const p = picker(role)
      expect(p.showGrantedOnly.value).toBe(false)
      p.succeeded('', 0)
      expect(p.showGrantedOnly.value, role).toBe(shown)
    }
  })

  it('a search tells about the whole list only when it finds something', () => {
    const p = picker()
    p.succeeded('', 3)
    p.succeeded('abc', 0)
    expect(p.showGrantedOnly.value).toBe(false)
    p.succeeded('', 0)
    p.succeeded('abc', 0)
    expect(p.showGrantedOnly.value).toBe(true)
    p.succeeded('abc', 1)
    expect(p.showGrantedOnly.value).toBe(false)
  })

  it('"没有匹配的…" only after a request that succeeded', () => {
    const p = picker()
    p.failed()
    expect(p.noDataText.value).toBe(PICKER_LOAD_FAILED)
    expect(p.showGrantedOnly.value).toBe(false)
    p.succeeded('abc', 0)
    expect(p.noDataText.value).toBe('没有匹配的数据集')
    p.failed()
    expect(p.noDataText.value).toBe(PICKER_LOAD_FAILED)
  })

  it('reset forgets both', () => {
    const p = picker()
    p.succeeded('', 0)
    p.failed()
    p.reset()
    expect(p.showGrantedOnly.value).toBe(false)
    expect(p.noDataText.value).toBe('没有匹配的数据集')
  })
})
