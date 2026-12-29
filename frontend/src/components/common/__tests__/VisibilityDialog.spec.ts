// VisibilityDialog (#643, PRD US-98, 按人可见范围设计 §8.1): modes per kind, the list, finding people, saving as a whole,
// and what the backend may refuse.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { h } from 'vue'
import { ApiError } from '../../../api/errors'
import type { CurrentUser, ReportVisibilitySettings, SelectableUser, VisibilityUser } from '../../../api/types'
import { SEARCH_DEBOUNCE_MS } from '../../../composables/useList'
import { useAuthStore } from '../../../stores/auth'
import { useUiStore } from '../../../stores/ui'
import { currentUsers } from '../../../test/fixtures/users'
import VisibilityDialog from '../VisibilityDialog.vue'

const api = vi.hoisted(() => ({
  getChartVisibility: vi.fn(),
  updateChartVisibility: vi.fn(),
  getDashboardVisibility: vi.fn(),
  updateDashboardVisibility: vi.fn(),
  getReportVisibility: vi.fn(),
  updateReportVisibility: vi.fn(),
  listSelectableUsers: vi.fn(),
}))
vi.mock('../../../api/endpoints/charts', () => api)
vi.mock('../../../api/endpoints/dashboards', () => api)
vi.mock('../../../api/endpoints/reports', () => api)
vi.mock('../../../api/endpoints/users', () => api)

const ui = vi.hoisted(() => ({ confirm: vi.fn(), success: vi.fn(), error: vi.fn() }))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessageBox: { confirm: ui.confirm },
  ElMessage: { success: ui.success, error: ui.error },
}))

const person = (userId: number, extra: Partial<VisibilityUser> = {}): VisibilityUser => ({
  userId, username: `u${userId}`, displayName: `用户${userId}`, role: 'VIEWER', enabled: true,
  grantedById: 2, grantedByName: 'editor', grantedAt: '2026-12-28T00:00:00Z', ...extra,
})
const option = (id: number, extra: Partial<SelectableUser> = {}): SelectableUser =>
  ({ id, username: `u${id}`, displayName: `用户${id}`, role: 'VIEWER', ...extra })
const settingsOf = (
  visibility: ReportVisibilitySettings['visibility'], users: VisibilityUser[] = [], version = 3,
): ReportVisibilitySettings => ({ visibility, users, version })
const pageOf = (items: SelectableUser[], total = items.length, page = 1) => ({ items, page, size: 50, total })
const refusal = (status: number, code: ConstructorParameters<typeof ApiError>[1]['code']) =>
  new ApiError(status, { code, message: `后端说明 ${code}`, requestId: 'r-1' })

let wrapper: VueWrapper
type Kind = 'CHART' | 'DASHBOARD' | 'REPORT'

async function open(kind: Kind = 'CHART', user: CurrentUser = currentUsers.EDITOR, slots = {}): Promise<void> {
  const auth = useAuthStore()
  auth.user = user
  auth.loaded = true
  wrapper = mount(VisibilityDialog, {
    props: { kind, resource: { id: 7, name: '销售额', ownerId: 2 } }, slots, attachTo: document.body,
  })
  await flushPromises()
}

const find = (test: string) => document.body.querySelector<HTMLElement>(`[data-test="${test}"]`)
function get(test: string): HTMLElement {
  const el = find(test)
  if (!el) throw new Error(`no ${test}`)
  return el
}
const text = (test: string) => get(test).textContent?.trim()
const isDisabled = (test: string) => (get(test) as HTMLButtonElement).disabled
async function click(test: string): Promise<void> {
  get(test).click()
  await flushPromises()
}
async function choose(mode: string): Promise<void> {
  get(`mode-${mode}`).querySelector('input')!.click()
  await flushPromises()
}
const tagsOf = (id: number) =>
  [...get(`member-${id}`).querySelectorAll('[data-test="member-tag"]')].map((t) => t.textContent?.trim())
const memberIds = () =>
  [...document.body.querySelectorAll('[data-test="member-list"] > li')].map((li) => Number(li.getAttribute('data-test')?.slice(7)))
async function search(q: string): Promise<void> {
  const input = document.body.querySelector<HTMLInputElement>('input[data-test="user-search"]')!
  input.value = q
  input.dispatchEvent(new Event('input'))
  await vi.advanceTimersByTimeAsync(SEARCH_DEBOUNCE_MS)
  await flushPromises()
}

beforeEach(() => {
  setActivePinia(createPinia())
  for (const fn of [...Object.values(api), ...Object.values(ui)]) fn.mockReset()
  api.getChartVisibility.mockResolvedValue(settingsOf('SPECIFIC_USERS', [person(4), person(5)]))
  api.getDashboardVisibility.mockResolvedValue(settingsOf('ALL_USERS'))
  api.getReportVisibility.mockResolvedValue(settingsOf('UNPUBLISHED'))
  api.listSelectableUsers.mockResolvedValue(pageOf([option(4), option(6), option(8, { role: 'EDITOR' })]))
  ui.confirm.mockResolvedValue('confirm')
})

afterEach(() => {
  wrapper?.unmount()
  document.body.innerHTML = ''
  vi.useRealTimers()
})

describe('modes and notices', () => {
  it('a chart has two modes and always the notice of §8.1', async () => {
    await open('CHART')
    expect(api.getChartVisibility).toHaveBeenCalledWith(7, expect.any(AbortSignal))
    expect(text('mode-SPECIFIC_USERS')).toBe('仅指定的人')
    expect(text('mode-ALL_USERS')).toBe('所有登录用户')
    expect(find('mode-UNPUBLISHED')).toBeNull()
    const notice = '可见范围内的用户都能看到这张图的数据，即使他们没有该数据源的使用授权。'
    expect(text('visibility-notice')).toBe(notice)
    expect(get('visibility-notice').querySelector('.el-alert__close-btn')).toBeNull()
    await choose('ALL_USERS')
    expect(text('visibility-notice')).toBe(notice)
  })

  it('a report has three modes and its own notice', async () => {
    await open('REPORT')
    expect(text('mode-UNPUBLISHED')).toBe('未发布（草稿）')
    expect(text('mode-hint-UNPUBLISHED')).toBe('仅你和管理员可见，需要数据源使用授权才能取数')
    expect(text('mode-SPECIFIC_USERS')).toBe('已发布 — 仅指定的人')
    expect(text('mode-ALL_USERS')).toBe('已发布 — 所有登录用户')
    expect(text('visibility-notice')).toBe(
      '发布后，可见范围内的用户都能查看和导出结果，并看到参数字段的全部取值，即使他们没有该数据源的使用授权。',
    )
  })

  it('a dashboard has two modes; its notice comes from the page, which knows the choice', async () => {
    api.updateDashboardVisibility.mockResolvedValue(settingsOf('SPECIFIC_USERS', [], 4))
    await open('DASHBOARD', currentUsers.EDITOR, {
      notice: ({ visibility }: { visibility: string }) => h('p', { 'data-test': 'own-notice' }, visibility),
    })
    expect(find('mode-UNPUBLISHED')).toBeNull()
    expect(find('visibility-notice')).toBeNull()
    expect(text('own-notice')).toBe('ALL_USERS')
    await choose('SPECIFIC_USERS')
    expect(text('own-notice')).toBe('SPECIFIC_USERS')
    await click('visibility-save')
    expect(api.updateDashboardVisibility).toHaveBeenCalledWith(7, { visibility: 'SPECIFIC_USERS', userIds: [], version: 3 })
  })

  it('an empty list means owner and ADMINs only, said from the point of view of the user', async () => {
    api.getChartVisibility.mockResolvedValue(settingsOf('SPECIFIC_USERS'))
    await open()
    expect(text('mode-hint-SPECIFIC_USERS')).toBe('仅你和管理员可见')
    expect(text('member-empty')).toBe('名单是空的')
    wrapper.unmount()
    await open('CHART', currentUsers.ADMIN)
    expect(text('mode-hint-SPECIFIC_USERS')).toBe('仅所有者和管理员可见（所有者降为查看者后，只有管理员可见）')
  })

  it('an ADMIN is told that an owner who became a VIEWER is not covered; the owner is not', async () => {
    const listed = settingsOf('SPECIFIC_USERS', [person(4)])
    api.getReportVisibility.mockResolvedValue(listed)
    ui.confirm.mockRejectedValue('cancel')
    await open('REPORT', currentUsers.ADMIN)
    expect(text('mode-hint-UNPUBLISHED')).toBe(
      '仅所有者和管理员可见（所有者降为查看者后，只有管理员可见），需要数据源使用授权才能取数',
    )
    expect(text('mode-hint-SPECIFIC_USERS')).toBe(
      '名单里的 1 人、所有者和管理员可见（所有者降为查看者后，在名单里才可见）',
    )
    await choose('UNPUBLISHED')
    await click('visibility-save')
    expect(ui.confirm.mock.calls[0][0]).toContain(
      '取消后只有所有者和管理员能看到它（所有者降为查看者后，只有管理员可见），名单会保留。',
    )
    wrapper.unmount()

    await open('REPORT')
    expect(text('mode-hint-SPECIFIC_USERS')).toBe('名单里的 1 人、你和管理员可见')
    expect(document.body.textContent).not.toContain('降为查看者')
  })
})

describe('the list', () => {
  it('marks disabled people, ADMINs and the owner who became a VIEWER; all can be removed', async () => {
    api.getChartVisibility.mockResolvedValue(settingsOf('SPECIFIC_USERS', [
      person(4), person(5, { enabled: false }), person(6, { role: 'ADMIN' }), person(2),
    ]))
    await open('CHART', currentUsers.ADMIN)
    expect(tagsOf(4)).toEqual([])
    expect(tagsOf(5)).toEqual(['已停用'])
    expect(tagsOf(6)).toEqual(['当前是管理员，默认可见'])
    expect(tagsOf(2)).toEqual(['原所有者，当前为查看者'])
    expect(isDisabled('visibility-save')).toBe(true)
    for (const id of [5, 6, 2]) await click(`member-remove-${id}`)
    api.updateChartVisibility.mockResolvedValue(settingsOf('SPECIFIC_USERS', [person(4)], 4))
    await click('visibility-save')
    expect(api.updateChartVisibility).toHaveBeenCalledWith(7, { visibility: 'SPECIFIC_USERS', userIds: [4], version: 3 })
  })

  it('stays, without effect, when everybody may see the chart, and is saved along', async () => {
    api.updateChartVisibility.mockResolvedValue(settingsOf('ALL_USERS', [person(4), person(5)], 4))
    await open()
    expect(find('list-inactive')).toBeNull()
    await choose('ALL_USERS')
    expect(text('list-inactive')).toContain('现在不起作用')
    expect(find('user-picker')).toBeNull()
    expect(memberIds()).toEqual([4, 5])
    await click('visibility-save')
    expect(api.updateChartVisibility).toHaveBeenCalledWith(7, { visibility: 'ALL_USERS', userIds: [4, 5], version: 3 })
  })

  it('shows a list that has no effect yet', async () => {
    api.getReportVisibility.mockResolvedValue(settingsOf('UNPUBLISHED', [person(4)]))
    await open('REPORT')
    expect(memberIds()).toEqual([4])
    expect(find('list-inactive')).not.toBeNull()
    await choose('SPECIFIC_USERS')
    expect(memberIds()).toEqual([4])
    expect(find('list-inactive')).toBeNull()
  })

  it('takes no more than 500 people', async () => {
    api.getChartVisibility.mockResolvedValue(
      settingsOf('SPECIFIC_USERS', Array.from({ length: 499 }, (_, i) => person(100 + i))),
    )
    await open()
    await click('user-add-6')
    expect(text('member-count')).toBe('500 人，最多 500 人')
    expect(isDisabled('user-add-8')).toBe(true)
    await click('member-remove-100')
    expect(isDisabled('user-add-8')).toBe(false)
  })
})

describe('finding people', () => {
  it('adds on top; whoever is on the list cannot be added again', async () => {
    await open()
    expect(api.listSelectableUsers).toHaveBeenCalledWith({ page: 1, size: 50 }, expect.any(AbortSignal))
    expect(isDisabled('user-add-4')).toBe(true)
    await click('user-add-6')
    expect(memberIds()).toEqual([6, 4, 5])
    expect(isDisabled('user-add-6')).toBe(true)
    await click('member-remove-6')
    expect(isDisabled('user-add-6')).toBe(false)
    expect(isDisabled('visibility-save'), 'nothing has changed').toBe(true)
  })

  it('searches once the typing stops, and pages through the matches', async () => {
    vi.useFakeTimers()
    await open()
    api.listSelectableUsers.mockResolvedValueOnce(pageOf([option(11), option(12)], 51))
    api.listSelectableUsers.mockResolvedValueOnce(pageOf([option(12), option(13)], 51, 2))
    const input = document.body.querySelector<HTMLInputElement>('input[data-test="user-search"]')!
    input.value = ' 张'
    input.dispatchEvent(new Event('input'))
    await vi.advanceTimersByTimeAsync(SEARCH_DEBOUNCE_MS - 1)
    expect(api.listSelectableUsers).toHaveBeenCalledTimes(1)
    await search(' 张三 ')
    expect(api.listSelectableUsers).toHaveBeenCalledTimes(2)
    expect(api.listSelectableUsers).toHaveBeenLastCalledWith({ page: 1, size: 50, q: '张三' }, expect.any(AbortSignal))
    expect(find('user-option-6')).toBeNull()

    await click('users-more')
    expect(api.listSelectableUsers).toHaveBeenLastCalledWith({ page: 2, size: 50, q: '张三' }, expect.any(AbortSignal))
    expect(document.body.querySelectorAll('[data-test^="user-option-"]')).toHaveLength(3)
    expect(find('users-more')).toBeNull()
  })

  it('ignores the answer to an older search', async () => {
    vi.useFakeTimers()
    let answer!: (page: unknown) => void
    api.listSelectableUsers.mockReturnValueOnce(new Promise((resolve) => (answer = resolve)))
    await open()
    await search('张三')
    answer(pageOf([option(99)]))
    await flushPromises()
    expect(find('user-option-99')).toBeNull()
    expect(find('user-option-6')).not.toBeNull()
  })

  it('leaves out the owner, but offers them again after they became a VIEWER', async () => {
    api.listSelectableUsers.mockResolvedValue(pageOf([option(2, { role: 'EDITOR' })]))
    await open('CHART', currentUsers.ADMIN)
    expect(find('user-option-2')).toBeNull()
    expect(find('users-empty')).not.toBeNull()
    wrapper.unmount()

    api.listSelectableUsers.mockResolvedValue(pageOf([option(2, { role: 'VIEWER' })]))
    await open('CHART', currentUsers.ADMIN)
    expect(text('user-option-2')).toContain('原所有者，当前为查看者')
    await click('user-add-2')
    expect(memberIds()).toEqual([2, 4, 5])
  })

  it('a failed search is said in place, with a retry; the list can still be saved', async () => {
    api.listSelectableUsers.mockRejectedValueOnce(refusal(500, 'INTERNAL_ERROR'))
    await open()
    expect(text('users-error')).toContain('用户加载失败')
    await click('member-remove-4')
    expect(isDisabled('visibility-save')).toBe(false)
    await click('users-retry')
    expect(find('user-option-6')).not.toBeNull()
    expect(find('users-error')).toBeNull()
  })
})

describe('saving', () => {
  it('hands over the new settings and the version before; the dialog is read again at every opening', async () => {
    const next = settingsOf('SPECIFIC_USERS', [person(5)], 4)
    api.updateChartVisibility.mockResolvedValue(next)
    await open()
    await click('member-remove-4')
    await click('visibility-save')
    expect(ui.confirm).not.toHaveBeenCalled()
    expect(ui.success).toHaveBeenCalledOnce()
    expect(wrapper.emitted('saved')).toEqual([[{ settings: next, previousVersion: 3 }]])
    wrapper.unmount()

    // Somebody on the list was deleted meanwhile: an old list would send them again, and be refused.
    api.getChartVisibility.mockResolvedValue(settingsOf('SPECIFIC_USERS', [person(9)], 6))
    await open()
    expect(api.getChartVisibility).toHaveBeenCalledTimes(2)
    await click('member-remove-9')
    await click('visibility-save')
    expect(api.updateChartVisibility).toHaveBeenLastCalledWith(7, { visibility: 'SPECIFIC_USERS', userIds: [], version: 6 })
  })

  it('a missing datasource grant is said in place; the draft stays and a smaller range can be saved', async () => {
    api.updateChartVisibility.mockRejectedValueOnce(refusal(403, 'DATASOURCE_NOT_GRANTED'))
    await open()
    await click('user-add-6')
    await click('visibility-save')
    expect(text('visibility-not-granted')).toBe('你没有相关数据源的使用授权，不能扩大可见范围；缩小可见范围仍可保存。')
    expect(wrapper.emitted()).toEqual({})
    expect(ui.error).not.toHaveBeenCalled()
    expect(memberIds()).toEqual([6, 4, 5])

    api.updateChartVisibility.mockResolvedValueOnce(settingsOf('SPECIFIC_USERS', [person(4)], 4))
    await click('member-remove-6')
    await click('member-remove-5')
    await click('visibility-save')
    expect(api.updateChartVisibility).toHaveBeenLastCalledWith(7, { visibility: 'SPECIFIC_USERS', userIds: [4], version: 3 })
    expect(wrapper.emitted('saved')).toHaveLength(1)
  })

  it('a refusal for want of a grant also says what the notice of the page knows about it', async () => {
    api.updateDashboardVisibility.mockRejectedValue(refusal(403, 'DATASOURCE_NOT_GRANTED'))
    const base = '你没有相关数据源的使用授权，不能扩大可见范围；缩小可见范围仍可保存。'
    let setHint!: (text: string | null) => void
    await open('DASHBOARD', currentUsers.EDITOR, {
      notice: ({ setRefusalHint }: { setRefusalHint: typeof setHint }) => {
        setHint = setRefusalHint
        return h('p')
      },
    })
    setHint('可能是别的图表。')
    await choose('SPECIFIC_USERS')
    expect(document.body.textContent).not.toContain('可能是别的图表。')
    await click('visibility-save')
    expect(text('visibility-not-granted')).toBe(`${base}可能是别的图表。`)
    setHint(null)
    await flushPromises()
    expect(text('visibility-not-granted')).toBe(base)
  })

  it('taking a report back asks first; publishing it to nobody does not', async () => {
    api.updateReportVisibility.mockResolvedValue(settingsOf('SPECIFIC_USERS', [], 4))
    await open('REPORT')
    await choose('SPECIFIC_USERS')
    await click('visibility-save')
    expect(ui.confirm).not.toHaveBeenCalled()
    expect(api.updateReportVisibility).toHaveBeenCalledExactlyOnceWith(7, { visibility: 'SPECIFIC_USERS', userIds: [], version: 3 })
    wrapper.unmount()

    api.getReportVisibility.mockResolvedValue(settingsOf('SPECIFIC_USERS', [person(4)], 4))
    ui.confirm.mockRejectedValueOnce('cancel')
    await open('REPORT')
    await choose('UNPUBLISHED')
    await click('visibility-save')
    expect(ui.confirm.mock.calls[0][0]).toContain('确定取消发布报表「销售额」？取消后只有所有者和管理员能看到它，名单会保留。')
    expect(ui.confirm.mock.calls[0][0]).toContain('包括只发布给指定的人')
    expect(api.updateReportVisibility).toHaveBeenCalledOnce()
    await click('visibility-save')
    expect(api.updateReportVisibility).toHaveBeenLastCalledWith(7, { visibility: 'UNPUBLISHED', userIds: [4], version: 4 })
  })

  it('a conflict opens the shared dialog, whose reload reads this dialog again', async () => {
    const reloadPage = vi.fn()
    useUiStore().registerConflictReload(reloadPage)
    await open()
    await click('member-remove-4')
    useUiStore().openConflict(refusal(409, 'VERSION_CONFLICT'))
    api.getChartVisibility.mockResolvedValue(settingsOf('ALL_USERS', [], 9))
    await useUiStore().conflict?.reload()
    expect(reloadPage).not.toHaveBeenCalled()
    await choose('SPECIFIC_USERS')
    await click('visibility-save')
    expect(api.updateChartVisibility).toHaveBeenLastCalledWith(7, { visibility: 'SPECIFIC_USERS', userIds: [], version: 9 })
  })

  it('shows what is wrong with a person at that person', async () => {
    api.updateChartVisibility.mockRejectedValueOnce(new ApiError(400, {
      code: 'VALIDATION_FAILED', message: 'x',
      fieldErrors: [{ field: 'userIds[0]', code: 'INVALID_VALUE', message: '不能添加已停用的用户' }],
    }))
    await open()
    await click('user-add-6')
    await click('visibility-save')
    expect(get('member-6').querySelector('[data-test="member-error"]')?.textContent?.trim()).toBe('不能添加已停用的用户')
    expect(find('member-errors')).not.toBeNull()
    await click('member-remove-6')
    expect(find('member-errors')).toBeNull()
  })

  it.each([
    [403, 'RESOURCE_NOT_VISIBLE'], [403, 'FORBIDDEN'], [404, 'NOT_FOUND'],
  ] as const)('%s %s is left to the page, when opening and when saving', async (status, code) => {
    const error = refusal(status, code)
    api.getChartVisibility.mockRejectedValueOnce(error)
    await open()
    expect(wrapper.emitted('refused')).toEqual([[error]])
    wrapper.unmount()

    api.updateChartVisibility.mockRejectedValueOnce(error)
    await open()
    await choose('ALL_USERS')
    await click('visibility-save')
    expect(wrapper.emitted('refused')).toEqual([[error]])
    expect(ui.error).not.toHaveBeenCalled()
  })

  it('another failure to load can be retried', async () => {
    api.getChartVisibility.mockRejectedValueOnce(refusal(500, 'INTERNAL_ERROR'))
    await open()
    expect(text('visibility-load-error')).toContain('后端说明 INTERNAL_ERROR')
    expect(isDisabled('visibility-save')).toBe(true)
    await click('visibility-retry')
    expect(memberIds()).toEqual([4, 5])
  })

  it('cannot be closed or saved twice while saving; a failure after the page was left is still told', async () => {
    let fail!: (e: unknown) => void
    api.updateChartVisibility.mockReturnValue(new Promise((_, reject) => (fail = reject)))
    await open()
    await choose('ALL_USERS')
    await click('visibility-save')
    await click('visibility-save')
    expect(api.updateChartVisibility).toHaveBeenCalledOnce()
    expect(isDisabled('visibility-cancel')).toBe(true)
    wrapper.unmount()
    fail(refusal(409, 'VERSION_CONFLICT'))
    await flushPromises()
    expect(useUiStore().conflict).toBeNull()
    expect(ui.error).toHaveBeenCalledOnce()
    expect(ui.error.mock.calls[0][0].message.props.message).toBe(
      '「销售额」的可见范围没有保存：后端说明 VERSION_CONFLICT',
    )
  })

  it('cancel changes nothing', async () => {
    await open()
    await click('member-remove-4')
    await click('visibility-cancel')
    expect(wrapper.emitted('close')).toHaveLength(1)
    expect(api.updateChartVisibility).not.toHaveBeenCalled()
  })
})
