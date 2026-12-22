// "查看 SQL" dialog (#374, PRD US-94): content, plain-text rendering, copying, ignored filters,
// errors inside the dialog, and dropping responses that are no longer wanted.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { ApiError } from '../../../api/errors'
import type { GeneratedSql } from '../../../api/types'
import { dashboardGeneratedSql, generatedSql } from '../../../test/fixtures/generatedSql'
import ViewSqlDialog, { type ViewSqlRequest } from '../ViewSqlDialog.vue'

const clipboard = vi.hoisted(() => ({ copyText: vi.fn() }))
vi.mock('../../../utils/clipboard', () => clipboard)

let wrapper: VueWrapper

const find = (name: string) => document.body.querySelector<HTMLElement>(`[data-test="${name}"]`)
const text = (name: string) => find(name)?.textContent?.trim()

async function open(request: Partial<ViewSqlRequest> = {}, stubs: Record<string, boolean> = {}): Promise<void> {
  wrapper = mount(ViewSqlDialog, {
    props: { request: { load: () => Promise.resolve(generatedSql), ...request } },
    attachTo: document.body,
    global: { stubs },
  })
  await flushPromises()
}

beforeEach(() => {
  clipboard.copyText.mockReset().mockResolvedValue(true)
})

afterEach(() => {
  wrapper?.unmount()
  document.body.innerHTML = ''
})

describe('ViewSqlDialog (US-94)', () => {
  it('shows the SQL, parameters, dialect, time zone, row limit and fingerprint', async () => {
    await open({ chartName: '各区域销售额' })

    expect(document.body.querySelector('.el-dialog__title')?.textContent).toBe('查看 SQL · 各区域销售额')
    expect(find('view-sql-text')?.textContent).toBe(generatedSql.sql)
    expect(text('view-sql-datasource-type')).toBe('PostgreSQL')
    expect(text('view-sql-timezone')).toBe('Asia/Shanghai')
    expect(text('view-sql-limit')).toMatch(/^1000（/)
    expect(text('view-sql-sha256')).toContain('0123456789abcdef')
    const rows = [...document.body.querySelectorAll('[data-test="view-sql-param"]')].map((tr) =>
      [...tr.querySelectorAll('td')].map((td) => td.textContent?.trim()),
    )
    // Values are the bound strings: escaped LIKE pattern, no precision lost on big integers.
    expect(rows).toEqual([
      ['1', '文本', '%50!%%'],
      ['2', '整数', '9007199254740993'],
    ])
    expect(find('view-sql-ignored-filters')).toBeNull()
  })

  it('says so when there are no parameters, and makes an empty string visible', async () => {
    await open({ load: () => Promise.resolve({ ...generatedSql, params: [] }) })
    expect(text('view-sql-no-params')).toBe('没有参数')
    expect(find('view-sql-params')).toBeNull()

    await wrapper.setProps({
      request: {
        load: () => Promise.resolve({ ...generatedSql, params: [{ index: 1, type: 'STRING', value: '' }] }),
      },
    })
    await flushPromises()
    expect(text('view-sql-param')).toContain('（空字符串）')
  })

  it('renders markup in the SQL, parameters, filter names and errors as plain text', async () => {
    const html = '<img src=x onerror="alert(1)">'
    await open({
      filters: [{ id: 'f1', name: html }],
      load: () =>
        Promise.resolve({
          ...generatedSql,
          sql: `SELECT '${html}'`,
          params: [{ index: 1, type: 'STRING', value: html }],
          ignoredFilterIds: ['f1'],
        }),
    })
    expect(find('view-sql-text')?.textContent).toBe(`SELECT '${html}'`)
    expect(text('view-sql-param')).toContain(html)
    expect(text('view-sql-ignored-filters')).toContain(html)
    expect(document.body.querySelector('img')).toBeNull()

    await wrapper.setProps({
      request: { load: () => Promise.reject(new ApiError(422, { code: 'SQL_PARSE_ERROR', message: html })) },
    })
    await flushPromises()
    expect(text('view-sql-error')).toContain(html)
    expect(document.body.querySelector('img')).toBeNull()
  })

  it('copies the SQL exactly and reports the outcome', async () => {
    await open()
    find('view-sql-copy')?.click()
    await flushPromises()
    expect(clipboard.copyText).toHaveBeenCalledWith(generatedSql.sql)
    expect(text('view-sql-copy')).toBe('已复制')

    clipboard.copyText.mockResolvedValue(false)
    find('view-sql-copy')?.click()
    await flushPromises()
    expect(text('view-sql-copy')).toBe('复制失败，请手动选择')
  })

  it('names the filters that do not apply to the chart', async () => {
    await open({
      filters: [
        { id: 'f_region', name: '区域' },
        { id: 'f_order_date', name: '下单日期' },
      ],
      load: () => Promise.resolve(dashboardGeneratedSql),
    })
    expect(text('view-sql-ignored-filters')).toBe('这些筛选器不作用于本图表：下单日期')
  })

  it('shows the 403 explanation for SQL datasets with the request ID, and no SQL', async () => {
    await open({
      load: () =>
        Promise.reject(
          new ApiError(403, {
            code: 'FORBIDDEN',
            message: 'SQL 数据集的查询语句只有管理员能查看',
            requestId: 'req-403',
          }),
        ),
    })
    expect(text('view-sql-error')).toContain('SQL 数据集的查询语句只有管理员能查看')
    expect(text('view-sql-error')).toContain('req-403')
    expect(find('view-sql-content')).toBeNull()
    expect(find('view-sql-copy')).toBeNull()
  })

  it('shows field errors of a 400', async () => {
    await open({
      load: () =>
        Promise.reject(
          new ApiError(400, {
            code: 'VALIDATION_FAILED',
            message: '请求参数不合法',
            fieldErrors: [
              { field: 'filterValues[0].filterId', code: 'NOT_FOUND', message: '筛选器不属于该仪表盘' },
            ],
          }),
        ),
    })
    expect(text('view-sql-error-detail')).toBe('筛选器不属于该仪表盘')
  })

  it('closes on 401 (the global handler goes to the login page)', async () => {
    await open({ load: () => Promise.reject(new ApiError(401, { code: 'UNAUTHENTICATED', message: '未登录' })) })
    expect(wrapper.emitted('close')).toHaveLength(1)
    expect(find('view-sql-error')).toBeNull()
  })

  it('aborts and ignores the previous request when closed or replaced', async () => {
    let resolveFirst!: (value: GeneratedSql) => void
    let firstSignal!: AbortSignal
    await open({
      load: (signal) => {
        firstSignal = signal
        return new Promise((resolve) => { resolveFirst = resolve })
      },
    })
    expect(text('view-sql-loading')).toBe('正在生成 SQL…')

    await wrapper.setProps({ request: null })
    expect(firstSignal.aborted).toBe(true)

    await wrapper.setProps({
      request: { load: () => Promise.resolve({ ...generatedSql, sql: 'SELECT 2' }) },
    })
    await flushPromises()
    resolveFirst({ ...generatedSql, sql: 'SELECT 1' })
    await flushPromises()
    expect(find('view-sql-text')?.textContent).toBe('SELECT 2')
  })

  it('emits close from the footer button', async () => {
    await open()
    find('view-sql-close')?.click()
    expect(wrapper.emitted('close')).toHaveLength(1)
  })

  // el-dialog reports X and Esc only after its leave transition, which Vue Test Utils stubs by default.
  it.each([
    ['the X button', () => document.body.querySelector<HTMLElement>('.el-dialog__headerbtn')?.click()],
    ['Esc', () => document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape' }))],
  ])('emits close from %s', async (_how, close) => {
    await open({}, { transition: false })
    expect(wrapper.emitted('close')).toBeUndefined()
    close()
    await vi.waitFor(() => expect(wrapper.emitted('close')).toHaveLength(1))
  })

  describe('when the request is replaced', () => {
    const forbidden = () => new ApiError(403, { code: 'FORBIDDEN', message: '没有权限' })
    const replaceWith = async (load: ViewSqlRequest['load']) => {
      await wrapper.setProps({ request: { load } })
      await flushPromises()
    }
    const pending = () => new Promise<GeneratedSql>(() => {})

    it('clears the previous error', async () => {
      await open({ load: () => Promise.reject(forbidden()) })
      expect(find('view-sql-error')).not.toBeNull()

      await replaceWith(() => Promise.resolve(generatedSql))
      expect(find('view-sql-error')).toBeNull()
      expect(find('view-sql-text')?.textContent).toBe(generatedSql.sql)
    })

    it('clears the previous SQL before the new response arrives', async () => {
      await open()
      expect(find('view-sql-content')).not.toBeNull()

      await replaceWith(pending)
      expect(find('view-sql-content')).toBeNull()
      expect(text('view-sql-loading')).toBe('正在生成 SQL…')
    })

    it('resets the copy state', async () => {
      await open()
      find('view-sql-copy')?.click()
      await flushPromises()
      expect(text('view-sql-copy')).toBe('已复制')

      await replaceWith(() => Promise.resolve({ ...generatedSql, sql: 'SELECT 2' }))
      expect(text('view-sql-copy')).toBe('复制 SQL')
    })

    it('does not report a copy of the previous SQL as a copy of the new one', async () => {
      let finishCopy!: (ok: boolean) => void
      clipboard.copyText.mockReturnValue(new Promise((resolve) => { finishCopy = resolve }))
      await open()
      find('view-sql-copy')?.click()

      await replaceWith(() => Promise.resolve({ ...generatedSql, sql: 'SELECT 2' }))
      finishCopy(true)
      await flushPromises()
      expect(text('view-sql-copy')).toBe('复制 SQL')
    })

    it('ignores the previous request failing after the new one succeeded', async () => {
      let rejectFirst!: (reason: unknown) => void
      let firstSignal!: AbortSignal
      await open({
        load: (signal) => {
          firstSignal = signal
          return new Promise((_resolve, reject) => { rejectFirst = reject })
        },
      })

      await replaceWith(() => Promise.resolve({ ...generatedSql, sql: 'SELECT 2' }))
      expect(firstSignal.aborted).toBe(true)
      rejectFirst(forbidden())
      await flushPromises()
      expect(find('view-sql-error')).toBeNull()
      expect(find('view-sql-text')?.textContent).toBe('SELECT 2')
    })
  })

  it('does not show an aborted request as an error', async () => {
    const consoleError = vi.spyOn(console, 'error').mockImplementation(() => {})
    try {
      await open({ load: () => Promise.reject(new DOMException('aborted', 'AbortError')) })
      expect(find('view-sql-error')).toBeNull()
      expect(consoleError).not.toHaveBeenCalled()
    } finally {
      consoleError.mockRestore()
    }
  })

  it('aborts the pending request on unmount', async () => {
    let signal!: AbortSignal
    await open({
      load: (s) => {
        signal = s
        return new Promise(() => {})
      },
    })
    expect(signal.aborted).toBe(false)
    wrapper.unmount()
    expect(signal.aborted).toBe(true)
  })
})
