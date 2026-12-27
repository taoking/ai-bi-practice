import { describe, expect, it } from 'vitest'
import { ApiError } from '../../api/errors'
import { classifyReportError } from '../renderError'

describe('classifyReportError (架构 §3.7, openapi.yaml `renderReport`)', () => {
  it('returns null for UNAUTHENTICATED (handled globally by http.ts)', () => {
    expect(classifyReportError(new ApiError(401, { code: 'UNAUTHENTICATED', message: '未登录' }))).toBeNull()
  })

  it('classifies REPORT_NOT_PUBLISHED, DATASOURCE_NOT_GRANTED, NOT_FOUND', () => {
    expect(
      classifyReportError(
        new ApiError(403, { code: 'REPORT_NOT_PUBLISHED', message: '报表尚未发布', requestId: 'req-1' }),
      ),
    ).toEqual({
      kind: 'not-published',
      message: '报表尚未发布',
      requestId: 'req-1',
      retryable: false,
    })

    expect(
      classifyReportError(
        new ApiError(403, { code: 'DATASOURCE_NOT_GRANTED', message: '无数据源授权', requestId: 'req-2' }),
      ),
    ).toEqual({
      kind: 'not-granted',
      message: '无数据源授权',
      requestId: 'req-2',
      retryable: false,
    })

    expect(
      classifyReportError(
        new ApiError(404, { code: 'NOT_FOUND', message: '报表不存在', requestId: 'req-3' }),
      ),
    ).toEqual({
      kind: 'not-found',
      message: '报表不存在',
      requestId: 'req-3',
      retryable: false,
    })
  })

  it('classifies REPORT_INVALID with and without details.problems', () => {
    const withProblems = classifyReportError(
      new ApiError(422, {
        code: 'REPORT_INVALID',
        message: 'E4 会和 E3 展开的行重叠',
        requestId: 'req-inv',
        details: {
          problems: [
            {
              path: 'cells[3].leftParent',
              cellId: 'c-e4',
              relatedCellId: 'c-e3',
              reason: 'CELLS_OVERLAP',
              message: 'E4 会和 E3 展开的行重叠，请把 E4 的左父格改成 B3。',
            },
          ],
        },
      }),
    )
    expect(withProblems?.kind).toBe('invalid')
    expect(withProblems?.problems).toHaveLength(1)
    expect(withProblems?.problems?.[0].message).toContain('E4')

    const redacted = classifyReportError(
      new ApiError(422, { code: 'REPORT_INVALID', message: '报表需要所有者处理', requestId: 'req-inv2' }),
    )
    expect(redacted).toEqual({
      kind: 'invalid',
      message: '报表需要所有者处理',
      requestId: 'req-inv2',
      problems: undefined,
      retryable: false,
    })
  })

  it('classifies REPORT_DATA_INVALID with and without details', () => {
    expect(
      classifyReportError(
        new ApiError(422, {
          code: 'REPORT_DATA_INVALID',
          message: 'C3 取的城市在同一组里有不止一个值，请改成分组或汇总',
          requestId: 'req-di',
          details: { reason: 'VALUE_NOT_UNIQUE', cellId: 'c-c3', sourceId: 's1' },
        }),
      ),
    ).toEqual({
      kind: 'data-invalid',
      message: 'C3 取的城市在同一组里有不止一个值，请改成分组或汇总',
      requestId: 'req-di',
      dataInvalid: { reason: 'VALUE_NOT_UNIQUE', cellId: 'c-c3', sourceId: 's1' },
      retryable: false,
    })

    expect(
      classifyReportError(
        new ApiError(422, {
          code: 'REPORT_DATA_INVALID',
          message: '报表数据异常，请联系所有者',
          requestId: 'req-di2',
        }),
      ),
    ).toEqual({
      kind: 'data-invalid',
      message: '报表数据异常，请联系所有者',
      requestId: 'req-di2',
      retryable: false,
    })
  })

  it('classifies REPORT_TOO_LARGE with limit details and without details', () => {
    const resultCells = classifyReportError(
      new ApiError(422, {
        code: 'REPORT_TOO_LARGE',
        message: '报表结果太大',
        requestId: 'req-tl1',
        details: { limit: 'RESULT_CELLS', max: 100000 },
      }),
    )
    expect(resultCells?.kind).toBe('too-large')
    expect(resultCells?.limitDetail).toBe('报表结果格子数超过上限（最多 100000 格）')

    const queryRows = classifyReportError(
      new ApiError(422, {
        code: 'REPORT_TOO_LARGE',
        message: '查询行数超限',
        details: { limit: 'QUERY_ROWS', max: 10000, sourceId: 's1' },
      }),
    )
    expect(queryRows?.limitDetail).toBe('单条查询结果超过上限（最多 10000 行）')

    const templateBytes = classifyReportError(
      new ApiError(422, {
        code: 'REPORT_TOO_LARGE',
        message: '模板太大',
        details: { limit: 'TEMPLATE_BYTES', max: 524288 },
      }),
    )
    expect(templateBytes?.limitDetail).toBe('模板体积超过上限（最多 512 KB）')

    const cellTextLength = classifyReportError(
      new ApiError(422, {
        code: 'REPORT_TOO_LARGE',
        message: '单格文字超过上限',
        details: { limit: 'CELL_TEXT_LENGTH', max: 32767, row: 2, column: 3 },
      }),
    )
    expect(cellTextLength?.limitDetail).toBe('单格文字长度超过 Excel 上限（最多 32767 个字符）')

    const resultTextLength = classifyReportError(
      new ApiError(422, {
        code: 'REPORT_TOO_LARGE',
        message: '插入参数的文字过长',
        details: { limit: 'RESULT_TEXT_LENGTH', max: 10000000 },
      }),
    )
    expect(resultTextLength?.limitDetail).toBe('插入参数的文字和结果是文字的公式合计过长（最多 10000000 个字符）')

    const redacted = classifyReportError(
      new ApiError(422, { code: 'REPORT_TOO_LARGE', message: '数据太多，请缩小参数范围' }),
    )
    expect(redacted?.limitDetail).toBeUndefined()
  })

  it('classifies QUERY_BUSY and general errors as retryable', () => {
    expect(
      classifyReportError(
        new ApiError(503, { code: 'QUERY_BUSY', message: '同时生成的报表已达上限', requestId: 'req-busy' }),
      ),
    ).toEqual({
      kind: 'busy',
      message: '同时生成的报表已达上限',
      requestId: 'req-busy',
      retryable: true,
    })

    expect(
      classifyReportError(
        new ApiError(504, { code: 'QUERY_TIMEOUT', message: '查询超时', requestId: 'req-to' }),
      ),
    ).toEqual({
      kind: 'general',
      message: '查询超时',
      requestId: 'req-to',
      retryable: true,
    })

    expect(classifyReportError(new Error('boom'), '兜底错误')).toEqual({
      kind: 'general',
      message: '兜底错误',
      retryable: true,
    })
  })
})

describe('classifyReportError: parameter values (#565)', () => {
  it('maps `parameters.<id>` errors by parameter ID, other validation errors stay general', () => {
    const error = (fields: string[]) =>
      new ApiError(400, {
        code: 'VALIDATION_FAILED',
        message: '请求参数有误',
        requestId: 'req-p',
        fieldErrors: fields.map((field) => ({ field, code: 'RANGE', message: `${field} 有误` })),
      })
    expect(classifyReportError(error(['parameters.p-1', 'parameters.p-2', 'other']))).toEqual({
      kind: 'parameters',
      message: '请求参数有误',
      requestId: 'req-p',
      parameterErrors: { 'p-1': 'parameters.p-1 有误', 'p-2': 'parameters.p-2 有误' },
      retryable: false,
    })
    expect(classifyReportError(error(['template']))).toEqual({
      kind: 'general',
      message: '请求参数有误',
      requestId: 'req-p',
      retryable: true,
    })
  })
})
