// "查看 SQL" dialog of reports (#674, PRD US-94): statements by source, what is not listed, plain text, copying and errors.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { ApiError } from '../../api/errors'
import type { ReportSql } from '../../api/types'
import { reportSql } from '../../test/fixtures/generatedSql'
import ReportSqlDialog, { type ReportSqlRequest } from '../ReportSqlDialog.vue'

const clipboard = vi.hoisted(() => ({ copyText: vi.fn() }))
vi.mock('../../utils/clipboard', () => clipboard)

let wrapper: VueWrapper

const all = (name: string, root: ParentNode = document.body) => [...root.querySelectorAll<HTMLElement>(`[data-test="${name}"]`)]
const texts = (name: string, root?: ParentNode) => all(name, root).map((el) => el.textContent?.trim())

async function open(request: Partial<ReportSqlRequest> = {}): Promise<void> {
  wrapper = mount(ReportSqlDialog, {
    props: { request: { basis: '已保存的报表', load: () => Promise.resolve(reportSql), ...request } },
    attachTo: document.body,
  })
  await flushPromises()
}
const openWith = (result: Partial<ReportSql>) => open({ load: () => Promise.resolve({ ...reportSql, ...result }) })
const fail = (status: number, body: ConstructorParameters<typeof ApiError>[1]) =>
  open({ load: () => Promise.reject(new ApiError(status, body)) })

beforeEach(() => {
  clipboard.copyText.mockReset().mockResolvedValue(true)
})

afterEach(() => {
  wrapper?.unmount()
  document.body.innerHTML = ''
})

describe('ReportSqlDialog (US-94)', () => {
  it('lists every source and statement in order, with its kind, cells and groups', async () => {
    await open({ name: '月报' })

    expect(document.body.querySelector('.el-dialog__title')?.textContent).toBe('查看 SQL · 月报')
    expect(texts('report-sql-basis')[0]).toMatch(/^按已保存的报表生成，未执行/)
    const sources = all('report-sql-source')
    expect(sources.map((el) => [texts('report-sql-source-name', el)[0], texts('report-sql-datasource', el)[0], texts('report-sql-timezone', el)[0]])).toEqual([
      ['来源「本月」', '#1（PostgreSQL）', 'Asia/Shanghai'],
      ['来源「上月」', '#1（PostgreSQL）', 'Asia/Shanghai'],
      ['来源「目标」', '#7（MySQL）', 'UTC'],
    ])
    const statements = sources.map((el) =>
      all('view-sql-statement', el).map((s) =>
        ['view-sql-statement-title', 'report-sql-cells', 'report-sql-groups', 'view-sql-text'].map((name) => texts(name, s)[0]),
      ),
    )
    expect(statements).toEqual([
      [
        ['语句 1：汇总', 'C5', '无，整份合计', 'SELECT SUM(t."amount") FROM "orders" t'],
        ['语句 2：汇总', '无，只用来取分组有哪些值', 'A3', 'SELECT t."region" FROM "orders" t WHERE t."region" = ?'],
        ['语句 3：明细', 'B4、AA4', '无', 'SELECT detail'],
      ],
      [['语句 4：取唯一值', 'D3', 'A3、B3', 'SELECT unique']],
      [],
    ])
    expect(sources.map((el) => texts('report-sql-unused', el))).toEqual([[], [], ['没有格子用到，不取数。']])
    expect(texts('view-sql-param')).toEqual(['1文本华东'])
    expect(texts('view-sql-limit')[0]).toBe('10000（SQL 里的 LIMIT 多 1，多读到一行就报错，不截断）')
    expect(texts('view-sql-sha256')[3]).toContain('4'.repeat(16))
  })

  it('says how many alignment queries are left out, of which sources and why, and that checks may come on top', async () => {
    await open()
    const [note] = texts('report-sql-alignments')
    expect(note).toContain('另有 1 条对齐查询没有列出')
    expect(texts('report-sql-alignment')).toEqual(['A3：来源「本月」、「上月」'])
    expect(note).toContain('取决于前面查询的结果')
    expect(note).toContain('排序规则检查')
  })

  it('says nothing about alignment when there is none', async () => {
    await openWith({ alignments: [] })
    expect(all('report-sql-alignments')).toEqual([])
    expect(document.body.textContent).not.toContain('排序规则')
  })

  it('a report without sources runs nothing', async () => {
    await openWith({ sources: [], alignments: [] })
    expect(texts('report-sql-no-sources')).toEqual(['这份报表没有数据来源，不取数。'])
  })

  it('renders markup in names, SQL, parameters and errors as plain text', async () => {
    const html = '<img src=x onerror="alert(1)">'
    const [source] = reportSql.sources
    const statement = { ...source.statements[0], sql: html, params: [{ index: 1, type: 'STRING' as const, value: html }] }
    await openWith({ sources: [{ ...source, name: html, statements: [statement] }] })
    expect(texts('view-sql-text')).toEqual([html])
    for (const name of ['report-sql-source-name', 'report-sql-alignment', 'view-sql-param']) expect(texts(name)[0]).toContain(html)
    expect(document.body.querySelector('img')).toBeNull()

    wrapper.unmount()
    await fail(422, { code: 'SQL_PARSE_ERROR', message: html })
    expect(texts('view-sql-error')[0]).toContain(html)
    expect(document.body.querySelector('img')).toBeNull()
  })

  it('copies one statement', async () => {
    await open()
    all('view-sql-copy')[3].click()
    await flushPromises()
    expect(clipboard.copyText).toHaveBeenCalledWith('SELECT unique')
    expect(texts('view-sql-copy')).toEqual(['复制 SQL', '复制 SQL', '复制 SQL', '已复制'])
  })

  it.each([
    [403, 'FORBIDDEN', 'SQL 数据集的查询语句只有管理员能查看'],
    [403, 'DATASOURCE_NOT_GRANTED', '你没有这个数据源的使用授权'],
    [422, 'REPORT_TOO_LARGE', 'SQL 和参数的总长度超过 1000000 个字符'],
  ] as const)('%s %s: the message as it is', async (status, code, message) => {
    await fail(status, { code, message, requestId: 'r-1' })
    expect(texts('view-sql-error')[0]).toContain(message)
    expect(texts('view-sql-error')[0]).toContain('r-1')
    expect(all('view-sql-error-detail')).toEqual([])
    expect(all('view-sql-content')).toEqual([])
  })

  it('lists wrong parameter values, and the further problems of a template', async () => {
    await fail(400, {
      code: 'VALIDATION_FAILED',
      message: '请求参数不正确',
      fieldErrors: [{ field: 'parameters.p1', code: 'NOT_FOUND', message: '报表不存在参数“p1”' }],
    })
    expect(texts('view-sql-error-detail')).toEqual(['报表不存在参数“p1”'])

    wrapper.unmount()
    const problem = (message: string) => ({ path: 'cells[0]', reason: 'FIELD_NOT_FOUND' as const, message })
    await fail(422, {
      code: 'REPORT_INVALID',
      message: 'A1 的字段不存在',
      details: { problems: [problem('A1 的字段不存在'), problem('B1 的字段不存在')] },
    })
    expect(texts('view-sql-error')[0]).toContain('A1 的字段不存在')
    expect(texts('view-sql-error-detail')).toEqual(['B1 的字段不存在'])
  })

  it('closing aborts the request', async () => {
    let signal: AbortSignal | undefined
    await open({ load: (s) => ((signal = s), new Promise(() => {})) })
    expect(texts('view-sql-loading')).toEqual(['正在生成 SQL…'])
    all('view-sql-close')[0].click()
    expect(wrapper.emitted('close')).toHaveLength(1)
    await wrapper.setProps({ request: null })
    expect(signal?.aborted).toBe(true)
  })
})
