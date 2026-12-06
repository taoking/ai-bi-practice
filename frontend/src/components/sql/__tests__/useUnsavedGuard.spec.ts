import { ref } from 'vue'
import { createMemoryHistory, createRouter } from 'vue-router'
import { describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import {
  isSqlDirty,
  UNSAVED_LEAVE_MESSAGE,
  UNSAVED_LEAVE_TITLE,
  useUnsavedGuard,
} from '../useUnsavedGuard'

describe('useUnsavedGuard: isSqlDirty', () => {
  it('compares SQL strings after normalizing line endings', () => {
    expect(isSqlDirty('SELECT 1\nFROM t', 'SELECT 1\nFROM t')).toBe(false)
    expect(isSqlDirty('SELECT 1\r\nFROM t', 'SELECT 1\nFROM t')).toBe(false)
    expect(isSqlDirty('SELECT 2\nFROM t', 'SELECT 1\nFROM t')).toBe(true)
  })
})

describe('useUnsavedGuard: beforeunload and route leave (US-34)', () => {
  it('blocks window beforeunload only while dirty and cleans up on unmount', () => {
    const dirty = ref(false)
    const wrapper = mount({
      setup() {
        useUnsavedGuard({ dirty, routeLeave: false })
        return () => null
      },
    })

    const cleanEvent = new Event('beforeunload', { cancelable: true })
    window.dispatchEvent(cleanEvent)
    expect(cleanEvent.defaultPrevented).toBe(false)

    dirty.value = true
    const dirtyEvent = new Event('beforeunload', { cancelable: true })
    window.dispatchEvent(dirtyEvent)
    expect(dirtyEvent.defaultPrevented).toBe(true)

    wrapper.unmount()
    const afterUnmountEvent = new Event('beforeunload', { cancelable: true })
    window.dispatchEvent(afterUnmountEvent)
    expect(afterUnmountEvent.defaultPrevented).toBe(false)
  })

  it('guards in-app Vue Router navigation and supports runWithoutGuard bypass', async () => {
    const dirty = ref(true)
    const confirmLeave = vi.fn<(...args: [string, string]) => Promise<boolean>>()
    let guardHandle: ReturnType<typeof useUnsavedGuard> | null = null

    const EditorRoute = {
      setup() {
        guardHandle = useUnsavedGuard({ dirty, confirmLeave })
        return () => null
      },
    }
    const OtherRoute = { setup: () => () => null }

    const router = createRouter({
      history: createMemoryHistory(),
      routes: [
        { path: '/editor', component: EditorRoute },
        { path: '/list', component: OtherRoute },
      ],
    })
    await router.push('/editor')
    await router.isReady()

    const wrapper = mount({ template: '<router-view />' }, { global: { plugins: [router] } })
    await flushPromises()

    // User cancels leave → stay on /editor.
    confirmLeave.mockResolvedValueOnce(false)
    await router.push('/list')
    expect(confirmLeave).toHaveBeenCalledWith(UNSAVED_LEAVE_MESSAGE, UNSAVED_LEAVE_TITLE)
    expect(router.currentRoute.value.path).toBe('/editor')

    // Bypass guard (e.g. immediately after save) → navigate without prompting.
    await guardHandle!.runWithoutGuard(() => router.push('/list'))
    expect(router.currentRoute.value.path).toBe('/list')
    expect(confirmLeave).toHaveBeenCalledTimes(1)

    // Go back to /editor, confirm leave → navigates.
    await router.push('/editor')
    await flushPromises()
    confirmLeave.mockResolvedValueOnce(true)
    await router.push('/list')
    expect(router.currentRoute.value.path).toBe('/list')
    expect(confirmLeave).toHaveBeenCalledTimes(2)

    // Clean state → navigates with no prompt.
    dirty.value = false
    await router.push('/editor')
    await flushPromises()
    await router.push('/list')
    expect(router.currentRoute.value.path).toBe('/list')
    expect(confirmLeave).toHaveBeenCalledTimes(2)

    wrapper.unmount()
  })
})
