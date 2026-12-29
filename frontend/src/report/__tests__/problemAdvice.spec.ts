// Verifies that `problemAdvice.ts` covers EVERY `ReportInvalidReason` and
// `ReportDataInvalidDetails.reason` defined in `docs/03-设计/openapi.yaml` without omissions.
import { describe, expect, it } from 'vitest'
import type { ReportCell, ReportProblem, ReportTemplate } from '../../api/types'
import { analyzeTemplateParents } from '../parents'
import {
  getDataInvalidReasonAdvice,
  getInvalidReasonAdvice,
  getProblemAdvice,
  REPORT_DATA_INVALID_REASON_ADVICE,
  REPORT_INVALID_REASON_ADVICE,
} from '../problemAdvice'

const [OPENAPI_RAW] = Object.values(
  import.meta.glob<string>('../../../../docs/03-设计/openapi.yaml', {
    eager: true,
    query: '?raw',
    import: 'default',
  }),
)

function parseReportInvalidReasonsFromOpenApi(): string[] {
  if (!OPENAPI_RAW) throw new Error('openapi.yaml not loaded')
  const text = OPENAPI_RAW
  const startMatch = /^ {4}ReportInvalidReason:\s*$/m.exec(text)
  if (!startMatch) throw new Error('ReportInvalidReason schema not found in openapi.yaml')
  const rest = text.slice(startMatch.index + startMatch[0].length)
  const enumStart = /^ {6}enum:\s*$/m.exec(rest)
  if (!enumStart) throw new Error('ReportInvalidReason enum not found in openapi.yaml')
  const afterEnum = rest.slice(enumStart.index + enumStart[0].length)
  const reasons: string[] = []
  for (const line of afterEnum.split('\n')) {
    const item = /^ {8}- ([A-Z0-9_]+)\s*$/.exec(line)
    if (item) {
      reasons.push(item[1])
    } else if (line.trim() !== '' && !line.startsWith('        ')) {
      break
    }
  }
  return reasons
}

function parseDataInvalidReasonsFromOpenApi(): string[] {
  const schema = /^ {4}ReportDataInvalidDetails:\s*$[\s\S]*?^ {8}reason:\s*$[\s\S]*?enum: \[([^\]]+)\]/m.exec(OPENAPI_RAW ?? '')
  if (!schema) throw new Error('ReportDataInvalidDetails.reason enum not found in openapi.yaml')
  return schema[1].split(',').map((reason) => reason.trim())
}

describe('report/problemAdvice.ts parity with openapi.yaml', () => {
  it('sends the user to the page settings too when the structure is wrong (#611)', () => {
    expect(getInvalidReasonAdvice('INVALID_STRUCTURE').advice).toContain('「页面设置」')
  })

  it('provides Chinese label and actionable advice for every ReportInvalidReason in openapi.yaml', () => {
    const contractReasons = parseReportInvalidReasonsFromOpenApi()
    expect(contractReasons.length).toBeGreaterThanOrEqual(48)

    const mappedReasons = Object.keys(REPORT_INVALID_REASON_ADVICE).sort()
    expect(mappedReasons).toEqual([...contractReasons].sort())

    for (const reason of contractReasons) {
      const info = getInvalidReasonAdvice(reason)
      expect(info.label.trim().length, `empty label for ${reason}`).toBeGreaterThan(0)
      expect(info.advice.trim().length, `empty advice for ${reason}`).toBeGreaterThan(0)
      expect(info.label, `fallback leaked for ${reason}`).not.toBe(reason)
    }
  })

  it('does the same for every ReportDataInvalidDetails.reason', () => {
    const contractReasons = parseDataInvalidReasonsFromOpenApi()
    expect(Object.keys(REPORT_DATA_INVALID_REASON_ADVICE).sort()).toEqual([...contractReasons].sort())
    for (const reason of contractReasons) {
      const info = getDataInvalidReasonAdvice(reason)
      expect(info.label, `fallback leaked for ${reason}`).not.toBe(reason)
      expect(info.advice.trim().length, `empty advice for ${reason}`).toBeGreaterThan(0)
    }
  })

  it('covers VALUE_NOT_UNIQUE and falls back gracefully on unknown future reasons', () => {
    expect(Object.keys(REPORT_DATA_INVALID_REASON_ADVICE)).toContain('VALUE_NOT_UNIQUE')
    const dataAdvice = getDataInvalidReasonAdvice('VALUE_NOT_UNIQUE')
    expect(dataAdvice.label).toContain('取值格')
    expect(dataAdvice.advice).toContain('分组')

    const futureInvalid = getInvalidReasonAdvice('FUTURE_FORMULA_ERROR')
    expect(futureInvalid.label).toBe('FUTURE_FORMULA_ERROR')
    expect(futureInvalid.advice.length).toBeGreaterThan(0)

    const futureData = getDataInvalidReasonAdvice('FUTURE_DATA_ERROR')
    expect(futureData.label).toBe('FUTURE_DATA_ERROR')
    expect(futureData.advice.length).toBeGreaterThan(0)
  })
})

describe('getProblemAdvice (#567)', () => {
  const samples = import.meta.glob<{ template: ReportTemplate; expect: Omit<ReportProblem, 'path' | 'message'> }>(
    '../../../../docs/03-设计/report-samples/invalid/*.json',
    { eager: true, import: 'default' },
  )
  function adviceForSample(name: string): string {
    const { template, expect: problem } = Object.entries(samples).find(([path]) => path.endsWith(`/${name}.json`))![1]
    return getProblemAdvice({ path: '', message: '', ...problem }, template, analyzeTemplateParents(template)).advice
  }

  it.each([
    ['cross-parent-down-in-right-block', 'C2 向右展开的块占 C 列，请把 C7 移到 C 列以外。'],
    ['cross-parent-right-in-down-block', 'A3 向下展开的块占第 3 行，请把 B3 移到第 3 行以外。'],
    ['cross-parent-explicit-up-on-down', '只能有左父格，请把它的上父格改回「自动」。'],
    ['cross-parent-detail-value-up', '只能有左父格，请把它的上父格改回「自动」。'],
    ['merge-crosses-block', '的合并范围包含'],
    ['parent-required-under-right-block', '指定这个块里的上父格，或把它移到'],
    ['parent-required', '指定这个块里的左父格，或把它移到第'],
  ])('says where to move the cell of %s', (name, text) => {
    expect(adviceForSample(name)).toContain(text)
  })

  it('points an out-of-grid header to page settings and keeps cell advice for other paths', () => {
    const sample = Object.entries(samples).find(([path]) => path.endsWith('/page-header-rows-out-of-grid.json'))![1]
    const { template } = sample
    const analysis = analyzeTemplateParents(template)
    const problem: ReportProblem = { path: 'page.headerRows.to', message: '', ...sample.expect }
    const advice = getProblemAdvice(problem, template, analysis)
    expect(advice.label).toContain('重复表头')
    expect(advice.advice).toContain('「页面设置」')
    expect(getProblemAdvice({ ...problem, path: 'cells[0].row' }, template, analysis)).toEqual(
      getInvalidReasonAdvice('OUT_OF_GRID'),
    )
  })

  it('falls back to the general advice without the other cell', () => {
    const cell: ReportCell = { id: 'a', row: 1, column: 1, content: { type: 'TEXT', text: '' } }
    const template: ReportTemplate = { templateVersion: 1, rowCount: 1, columnCount: 1, sources: [], cells: [cell] }
    const problem: ReportProblem = { path: 'cells[0]', cellId: 'a', reason: 'CROSS_PARENT', message: '' }
    expect(getProblemAdvice(problem, template, analyzeTemplateParents(template))).toEqual(getInvalidReasonAdvice('CROSS_PARENT'))
  })
})
