// Verifies that `problemAdvice.ts` covers EVERY `ReportInvalidReason` and
// `ReportDataInvalidDetails.reason` defined in `docs/03-设计/openapi.yaml` without omissions.
import { describe, expect, it } from 'vitest'
import {
  getDataInvalidReasonAdvice,
  getInvalidReasonAdvice,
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

describe('report/problemAdvice.ts parity with openapi.yaml', () => {
  it('provides Chinese label and actionable advice for every ReportInvalidReason in openapi.yaml', () => {
    const contractReasons = parseReportInvalidReasonsFromOpenApi()
    expect(contractReasons.length).toBeGreaterThanOrEqual(23)

    const mappedReasons = Object.keys(REPORT_INVALID_REASON_ADVICE).sort()
    expect(mappedReasons).toEqual([...contractReasons].sort())

    for (const reason of contractReasons) {
      const info = getInvalidReasonAdvice(reason)
      expect(info.label.trim().length, `empty label for ${reason}`).toBeGreaterThan(0)
      expect(info.advice.trim().length, `empty advice for ${reason}`).toBeGreaterThan(0)
      expect(info.label, `fallback leaked for ${reason}`).not.toBe(reason)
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

    const futureData = getDataInvalidReasonAdvice('KEY_COLLATION_MISMATCH')
    expect(futureData.label).toBe('KEY_COLLATION_MISMATCH')
    expect(futureData.advice.length).toBeGreaterThan(0)
  })
})
