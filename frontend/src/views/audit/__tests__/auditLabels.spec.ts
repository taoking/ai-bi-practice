// Texts of audit records (US-93): known values in Chinese, unknown ones as they are.
import { describe, expect, it } from 'vitest'
import { formatDateTimeSeconds } from '../../../utils/format'
import { actionLabel, actorLabel, detailRows, targetLabel } from '../auditLabels'

/** `label: value` of each row. */
function texts(details: Record<string, unknown>, action?: string): string[] {
  return detailRows(details, action).map((r) => `${r.label}: ${r.value}`)
}

describe('actionLabel, actorLabel, targetLabel', () => {
  it('names known actions and shows unknown ones as they are', () => {
    expect(actionLabel('DATASET_SQL_UPDATED')).toBe('修改数据集 SQL')
    expect(actionLabel('DATASOURCE_ACCESS_CHANGED')).toBe('修改数据源使用授权')
    expect(actionLabel('CHART_EXPORTED')).toBe('导出图表')
    expect(actionLabel('REPORT_CREATED')).toBe('新建报表')
    expect(actionLabel('REPORT_UPDATED')).toBe('修改报表')
    expect(actionLabel('REPORT_PUBLISHED')).toBe('发布报表')
    expect(actionLabel('REPORT_UNPUBLISHED')).toBe('取消发布报表')
    expect(actionLabel('REPORT_EXPORTED')).toBe('导出报表')
    expect(actionLabel('REPORT_DELETED')).toBe('删除报表')
    expect(actionLabel('WIDGET_SENT')).toBe('WIDGET_SENT')
    expect(actionLabel('constructor')).toBe('constructor')
  })

  it('shows the username with the role at the time, or what kind of actor it was', () => {
    expect(actorLabel({ type: 'USER', id: 1, username: 'admin', role: 'ADMIN' })).toBe('admin（管理员）')
    expect(actorLabel({ type: 'USER', id: 7, username: null, role: 'EDITOR' })).toBe('用户 #7（编辑者）')
    expect(actorLabel({ type: 'SYSTEM', id: null, username: null, role: null })).toBe('系统')
    expect(actorLabel({ type: 'ANONYMOUS', id: null, username: null, role: null })).toBe('未登录')
  })

  it('shows type and name of the target', () => {
    expect(targetLabel({ type: 'CHART', id: 1, name: '销售额' })).toBe('图表「销售额」')
    expect(targetLabel({ type: 'REPORT', id: 1, name: '周报' })).toBe('报表「周报」')
    expect(targetLabel({ type: 'WIDGET', id: 1, name: '挂件' })).toBe('WIDGET「挂件」')
    expect(targetLabel(null)).toBe('—')
  })
})

describe('detailRows', () => {
  // Every key in the table of openapi.yaml `AuditLog.details`, written out: `details` is an open
  // object, so typecheck cannot tell when a label is missing or wrong.
  it.each([
    ['reason', '原因'],
    ['userKnown', '用户存在'],
    ['role', '角色'],
    ['bootstrap', '首次启动创建'],
    ['changedFields', '修改的内容'],
    ['roleFrom', '原角色'],
    ['roleTo', '新角色'],
    ['type', '数据源类型'],
    ['host', '主机'],
    ['port', '端口'],
    ['database', '数据库'],
    ['username', '用户名'],
    ['privilegeLevel', '权限检查结果'],
    ['changes', '连接信息变化'],
    ['findingCount', '写权限项数'],
    ['accessModeFrom', '原使用范围'],
    ['accessModeTo', '新使用范围'],
    ['addedUsers', '增加的用户'],
    ['removedUsers', '移除的用户'],
    ['addedCount', '增加的用户数'],
    ['removedCount', '移除的用户数'],
    ['trigger', '触发方式'],
    ['runId', '同步批次'],
    ['result', '结果'],
    ['tableCount', '表数'],
    ['columnCount', '字段数'],
    ['truncated', '已截断'],
    ['cause', '失败原因'],
    ['kind', '数据集类型'],
    ['datasourceId', '数据源 ID'],
    ['schema', 'Schema'],
    ['table', '表'],
    ['sqlLength', 'SQL 长度'],
    ['datasetSqlSha256', '数据集 SQL 指纹'],
    ['changedFieldCount', '元数据有变化的字段数'],
    ['sqlLengthFrom', '原 SQL 长度'],
    ['sqlLengthTo', '新 SQL 长度'],
    ['datasetSqlSha256From', '原数据集 SQL 指纹'],
    ['datasetSqlSha256To', '新数据集 SQL 指纹'],
    ['fieldsAdded', '新增字段数'],
    ['fieldsRemoved', '移除字段数'],
    ['chartType', '图表类型'],
    ['datasetId', '数据集 ID'],
    ['chartCount', '图表数'],
    ['filterCount', '筛选器数'],
    ['datasetIds', '涉及的数据集 ID'],
    ['cellCount', '格子数'],
    ['visibilityFrom', '原可见范围'],
    ['visibilityTo', '新可见范围'],
    ['parameterNames', '使用的参数'],
    ['fileBytes', '文件大小'],
    ['retentionDays', '保留天数'],
    ['cutoff', '截止时间（清理早于它的记录）'],
    ['rowCount', '到期行数'],
  ])('labels %s as %s', (key, label) => {
    expect(detailRows({ [key]: 1 })[0].label).toBe(label)
  })

  it('labels known keys and translates their values', () => {
    expect(texts({ reason: 'ACCOUNT_DISABLED', userKnown: true })).toEqual(['原因: 账号已禁用', '用户存在: 是'])
    expect(texts({ changedFields: ['displayName', 'role'], roleFrom: 'VIEWER', roleTo: 'EDITOR' })).toEqual([
      '修改的内容: 显示名、角色',
      '原角色: 查看者',
      '新角色: 编辑者',
    ])
    expect(texts({ type: 'MYSQL', port: 3306, privilegeLevel: 'READ_ONLY' })).toEqual([
      '数据源类型: MySQL',
      '端口: 3306',
      '权限检查结果: 只读',
    ])
    expect(texts({ trigger: 'AUTO', result: 'FAILED', cause: 'SQLSTATE 08001' })).toEqual([
      '触发方式: 新建后自动',
      '结果: 失败',
      '失败原因: SQLSTATE 08001',
    ])
    expect(texts({ kind: 'TABLE', chartType: 'BAR' })).toEqual(['数据集类型: 单表', '图表类型: 柱状图'])
    const cutoff = '2025-12-22T03:02:01Z'
    expect(detailRows({ cutoff })[0].value).toBe(formatDateTimeSeconds(cutoff))
  })

  it('says so when a save changed nothing', () => {
    expect(texts({ changedFields: [] })).toEqual(['修改的内容: 没有改动'])
  })

  it('shows changes as from → to', () => {
    expect(texts({ changes: { host: { from: 'a', to: 'b' }, port: { from: 5432, to: 5433 } } })).toEqual([
      '连接信息变化: 主机：a → b；端口：5432 → 5433',
    ])
  })

  it('shows a change of datasource access: usernames, totals, and the modes in Chinese', () => {
    expect(
      texts({
        accessModeFrom: 'ALL_EDITORS',
        accessModeTo: 'GRANTED',
        addedUsers: [
          { id: 12, username: 'demo-editor' },
          { id: 13, username: 'demo-editor2' },
        ],
        removedUsers: [],
        addedCount: 2,
        removedCount: 0,
      }),
    ).toEqual([
      '原使用范围: 所有编辑者可用',
      '新使用范围: 只限指定的编辑者',
      '增加的用户: demo-editor、demo-editor2',
      '移除的用户: 无',
      '增加的用户数: 2',
      '移除的用户数: 0',
    ])
    // A mode this version does not know is shown as it is.
    expect(texts({ accessModeTo: 'SOMETHING_NEW' })).toEqual(['新使用范围: SOMETHING_NEW'])
    expect(texts({ addedUsers: 'x', removedUsers: [{ id: 5 }, 6] })).toEqual([
      '增加的用户: x',
      '移除的用户: {"id":5}、6',
    ])
  })

  it('shows a saved report: its datasets, cells and what changed', () => {
    expect(texts({ datasetIds: [3, 8], cellCount: 24, changedFields: ['name', 'template'] })).toEqual([
      '涉及的数据集 ID: 3、8',
      '格子数: 24',
      '修改的内容: 名称、报表模板',
    ])
    // A report with texts only uses no dataset.
    expect(texts({ datasetIds: [], cellCount: 0 })).toEqual(['涉及的数据集 ID: 无', '格子数: 0'])
    expect(texts({ datasetIds: 'x' })).toEqual(['涉及的数据集 ID: x'])
  })

  it('shows report publish/unpublish and export details', () => {
    expect(
      texts(
        { visibilityFrom: 'UNPUBLISHED', visibilityTo: 'ALL_USERS', datasetIds: [1, 2] },
        'REPORT_PUBLISHED',
      ),
    ).toEqual(['原可见范围: 未发布', '新可见范围: 已发布', '涉及的数据集 ID: 1、2'])
    expect(
      texts({ visibilityFrom: 'ALL_USERS', visibilityTo: 'UNPUBLISHED' }, 'REPORT_UNPUBLISHED'),
    ).toEqual(['原可见范围: 已发布', '新可见范围: 未发布'])
    expect(
      texts(
        {
          rowCount: 24,
          columnCount: 11,
          cellCount: 264,
          parameterNames: ['区域', '月份'],
          fileBytes: 12800,
        },
        'REPORT_EXPORTED',
      ),
    ).toEqual([
      '行数: 24',
      '列数: 11',
      '格子数: 264',
      '使用的参数: 区域、月份',
      '文件大小: 12.5 KB',
    ])
    expect(texts({ parameterNames: [], fileBytes: 512 }, 'REPORT_EXPORTED')).toEqual([
      '使用的参数: 无',
      '文件大小: 512 B',
    ])
    expect(texts({ fileBytes: 2 * 1024 * 1024 }, 'REPORT_EXPORTED')).toEqual(['文件大小: 2.0 MB'])
    expect(texts({ fileBytes: -1, visibilityTo: 'SPECIFIC_USERS' })).toEqual([
      '文件大小: -1',
      '新可见范围: 指定用户可见',
    ])
  })

  it('shows the scope before and after a visibility change', () => {
    expect(texts({ visibilityFrom: 'ALL_USERS', visibilityTo: 'SPECIFIC_USERS' }, 'CHART_VISIBILITY_CHANGED'))
      .toEqual(['原可见范围: 所有人可见', '新可见范围: 指定用户可见'])
  })

  it('labels chart export counts, file and effective dashboard conditions separately from purge counts', () => {
    expect(texts({
      chartType: 'BAR', datasetId: 1, rowCount: 25, columnCount: 3, truncated: true, fileBytes: 2048,
      dashboardId: 7, dashboardName: '销售额', filterIds: ['f_region'], crossFilterChartIds: [3, 5],
    }, 'CHART_EXPORTED')).toEqual([
      '图表类型: 柱状图', '数据集 ID: 1', '行数: 25', '列数: 3', '已截断: 是', '文件大小: 2.0 KB',
      '仪表盘 ID: 7', '仪表盘名称: 销售额', '生效的筛选器 ID: f_region', '生效的联动来源图 ID: 3、5',
    ])
    expect(texts({ filterIds: [], crossFilterChartIds: [] }, 'CHART_EXPORTED')).toEqual([
      '生效的筛选器 ID: 无', '生效的联动来源图 ID: 无',
    ])
  })

  it('shows unknown keys and values as they are', () => {
    expect(texts({ channel: 'mail', retry: { count: 2 }, on: true, none: null, toString: 1 })).toEqual([
      'channel: mail',
      'retry: {"count":2}',
      'on: true',
      'none: null',
      'toString: 1',
    ])
    expect(texts({ chartType: 'RADAR', kind: 'constructor', changedFields: ['theme'] })).toEqual([
      '图表类型: RADAR',
      '数据集类型: constructor',
      '修改的内容: theme',
    ])
  })

  it('does not fail on known keys with an unexpected kind of value', () => {
    expect(
      texts({ changedFields: 'name', changes: { host: 'x' }, userKnown: 'yes', role: 1, cutoff: 5, chartType: null }),
    ).toEqual([
      '修改的内容: name',
      '连接信息变化: 主机：x',
      '用户存在: yes',
      '角色: 1',
      '截止时间（清理早于它的记录）: 5',
      '图表类型: null',
    ])
    expect(texts({ changes: ['host'] })).toEqual(['连接信息变化: ["host"]'])
  })
})
