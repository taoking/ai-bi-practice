// Texts of audit records (US-93): known values in Chinese, unknown ones as they are.
import { describe, expect, it } from 'vitest'
import { formatDateTimeSeconds } from '../../../utils/format'
import { actionLabel, actorLabel, detailRows, targetLabel } from '../auditLabels'

/** `label: value` of each row. */
function texts(details: Record<string, unknown>): string[] {
  return detailRows(details).map((r) => `${r.label}: ${r.value}`)
}

describe('actionLabel, actorLabel, targetLabel', () => {
  it('names known actions and shows unknown ones as they are', () => {
    expect(actionLabel('DATASET_SQL_UPDATED')).toBe('修改数据集 SQL')
    expect(actionLabel('REPORT_SENT')).toBe('REPORT_SENT')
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
    expect(targetLabel({ type: 'REPORT', id: 1, name: '周报' })).toBe('REPORT「周报」')
    expect(targetLabel(null)).toBe('—')
  })
})

describe('detailRows', () => {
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
