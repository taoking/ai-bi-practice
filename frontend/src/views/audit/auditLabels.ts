// Display texts for audit records (PRD US-93, openapi.yaml `AuditLog`). Maps keyed by contract
// enums are Records, so a new action fails typecheck until it gets a label. Responses may still
// hold values this version does not know (after a rollback): those are shown as they are.
import type {
  AuditAction,
  AuditActor,
  AuditTarget,
  AuditTargetType,
  ChartType,
  DatasetKind,
} from '../../api/types'
import { chartTypes } from '../../charts/index'
import { REPORT_VISIBILITY_LABELS } from '../../report/visibility'
import { ROLE_LABELS } from '../../stores/auth'
import { ACCESS_MODE_LABELS } from '../../utils/datasourceAccess'
import { EMPTY_CELL, formatDateTimeSeconds } from '../../utils/format'
import { DATASOURCE_TYPE_LABELS, PRIVILEGE_LABELS } from '../datasources/labels'

export const ACTION_LABELS: Readonly<Record<AuditAction, string>> = {
  LOGIN_SUCCEEDED: '登录成功',
  LOGIN_FAILED: '登录失败',
  LOGOUT: '登出',
  USER_CREATED: '新建用户',
  USER_UPDATED: '修改用户',
  USER_ROLE_CHANGED: '修改用户角色',
  USER_PASSWORD_RESET: '重置密码',
  USER_ENABLED: '启用用户',
  USER_DISABLED: '禁用用户',
  USER_DELETED: '删除用户',
  DATASOURCE_CREATED: '新建数据源',
  DATASOURCE_UPDATED: '修改数据源',
  DATASOURCE_WRITE_RISK_ACKNOWLEDGED: '确认写权限风险',
  DATASOURCE_ACCESS_CHANGED: '修改数据源使用授权',
  DATASOURCE_DELETED: '删除数据源',
  DATASOURCE_SYNC_STARTED: '开始同步元数据',
  DATASOURCE_SYNC_FINISHED: '同步元数据结束',
  DATASET_CREATED: '新建数据集',
  DATASET_UPDATED: '修改数据集',
  DATASET_SQL_UPDATED: '修改数据集 SQL',
  DATASET_DELETED: '删除数据集',
  CHART_CREATED: '新建图表',
  CHART_UPDATED: '修改图表',
  CHART_EXPORTED: '导出图表',
  CHART_DELETED: '删除图表',
  DASHBOARD_CREATED: '新建仪表盘',
  DASHBOARD_UPDATED: '修改仪表盘',
  DASHBOARD_DELETED: '删除仪表盘',
  REPORT_CREATED: '新建报表',
  REPORT_UPDATED: '修改报表',
  REPORT_PUBLISHED: '发布报表',
  REPORT_UNPUBLISHED: '取消发布报表',
  REPORT_EXPORTED: '导出报表',
  REPORT_DELETED: '删除报表',
  CHART_VISIBILITY_CHANGED: '修改图表可见范围',
  DASHBOARD_VISIBILITY_CHANGED: '修改仪表盘可见范围',
  REPORT_VISIBILITY_CHANGED: '修改报表可见范围',
  AUDIT_PURGED: '清理到期审计日志',
}

export const TARGET_TYPE_LABELS: Readonly<Record<AuditTargetType, string>> = {
  USER: '用户',
  DATASOURCE: '数据源',
  DATASET: '数据集',
  CHART: '图表',
  DASHBOARD: '仪表盘',
  REPORT: '报表',
}

type Labels = Readonly<Record<string, string>>

/** The label of `value`, or `value` itself. Own keys only: 'constructor' is not a label. */
function labelOf(labels: Labels, value: string): string {
  return Object.hasOwn(labels, value) ? labels[value] : value
}

export function actionLabel(action: string): string {
  return labelOf(ACTION_LABELS, action)
}

export function actorLabel(actor: AuditActor): string {
  if (actor.type === 'SYSTEM') return '系统'
  if (actor.type === 'ANONYMOUS') return '未登录'
  // The username is null when the user was deleted at that very moment.
  const name = actor.username ?? (actor.id === null ? actor.type : `用户 #${actor.id}`)
  return actor.role === null ? name : `${name}（${labelOf(ROLE_LABELS, actor.role)}）`
}

export function targetLabel(target: AuditTarget | null): string {
  return target ? `${labelOf(TARGET_TYPE_LABELS, target.type)}「${target.name}」` : EMPTY_CELL
}

// ---- details ----

const FIELD_LABELS: Labels = {
  name: '名称',
  description: '描述',
  displayName: '显示名',
  role: '角色',
  host: '主机',
  port: '端口',
  database: '数据库',
  username: '用户名',
  password: '密码',
  timezone: '时区',
  fields: '字段元数据',
  spec: '图表配置',
  layout: '布局',
  filters: '筛选器',
  template: '报表模板',
}

/** Strings as they are, anything else as JSON. */
function rawText(value: unknown): string {
  return typeof value === 'string' ? value : JSON.stringify(value)
}

type Format = (value: unknown) => string

/** For values of the expected kind; others are shown raw. */
const enumText =
  (labels: Labels): Format =>
  (v) =>
    typeof v === 'string' ? labelOf(labels, v) : rawText(v)
const yesNo: Format = (v) => (typeof v === 'boolean' ? (v ? '是' : '否') : rawText(v))
const time: Format = (v) => (typeof v === 'string' ? formatDateTimeSeconds(v) : rawText(v))
const chartType: Format = (v) =>
  chartTypes.has(v as ChartType) ? chartTypes.get(v as ChartType).label : rawText(v)

const changedFields: Format = (v) => {
  if (!Array.isArray(v)) return rawText(v)
  if (v.length === 0) return '没有改动'
  return v.map((f) => (typeof f === 'string' ? labelOf(FIELD_LABELS, f) : rawText(f))).join('、')
}

function isObject(v: unknown): v is Record<string, unknown> {
  return typeof v === 'object' && v !== null && !Array.isArray(v)
}

/** `{ host: { from, to } }` → `主机：a → b`. */
const changes: Format = (v) => {
  if (!isObject(v)) return rawText(v)
  return Object.entries(v)
    .map(([field, change]) => {
      const text =
        isObject(change) && 'from' in change && 'to' in change
          ? `${rawText(change.from)} → ${rawText(change.to)}`
          : rawText(change)
      return `${labelOf(FIELD_LABELS, field)}：${text}`
    })
    .join('；')
}

/** `[{ id, username }]` → `a、b`. At most 50 are listed; the total is in a key of its own. */
const users: Format = (v) => {
  if (!Array.isArray(v)) return rawText(v)
  if (v.length === 0) return '无'
  return v.map((u) => (isObject(u) && typeof u.username === 'string' ? u.username : rawText(u))).join('、')
}

/** `[3, 8]` → `3、8`; `['月份', '区域']` → `月份、区域`. */
const list: Format = (v) => {
  if (!Array.isArray(v)) return rawText(v)
  return v.length === 0 ? '无' : v.map(rawText).join('、')
}

const byteSize: Format = (v) => {
  if (typeof v !== 'number' || !Number.isFinite(v) || v < 0) return rawText(v)
  if (v < 1024) return `${v} B`
  if (v < 1024 * 1024) return `${(v / 1024).toFixed(1)} KB`
  return `${(v / (1024 * 1024)).toFixed(1)} MB`
}

const KIND_LABELS: Readonly<Record<DatasetKind, string>> = { TABLE: '单表', SQL: 'SQL' }

/** The `details` keys of the contract: label, and how to show the value when raw is not enough. */
const DETAILS: Readonly<Record<string, readonly [label: string, format?: Format]>> = {
  reason: ['原因', enumText({ BAD_CREDENTIALS: '用户名或密码错误', ACCOUNT_DISABLED: '账号已禁用' })],
  userKnown: ['用户存在', yesNo],
  role: ['角色', enumText(ROLE_LABELS)],
  bootstrap: ['首次启动创建', yesNo],
  changedFields: ['修改的内容', changedFields],
  roleFrom: ['原角色', enumText(ROLE_LABELS)],
  roleTo: ['新角色', enumText(ROLE_LABELS)],
  type: ['数据源类型', enumText(DATASOURCE_TYPE_LABELS)],
  host: ['主机'],
  port: ['端口'],
  database: ['数据库'],
  username: ['用户名'],
  privilegeLevel: ['权限检查结果', enumText(PRIVILEGE_LABELS)],
  changes: ['连接信息变化', changes],
  findingCount: ['写权限项数'],
  accessModeFrom: ['原使用范围', enumText(ACCESS_MODE_LABELS)],
  accessModeTo: ['新使用范围', enumText(ACCESS_MODE_LABELS)],
  addedUsers: ['增加的用户', users],
  removedUsers: ['移除的用户', users],
  addedCount: ['增加的用户数'],
  removedCount: ['移除的用户数'],
  trigger: ['触发方式', enumText({ MANUAL: '手动', AUTO: '新建后自动' })],
  runId: ['同步批次'],
  result: ['结果', enumText({ SUCCEEDED: '成功', FAILED: '失败' })],
  tableCount: ['表数'],
  columnCount: ['字段数'],
  truncated: ['已截断', yesNo],
  cause: ['失败原因'],
  kind: ['数据集类型', enumText(KIND_LABELS)],
  datasourceId: ['数据源 ID'],
  schema: ['Schema'],
  table: ['表'],
  sqlLength: ['SQL 长度'],
  datasetSqlSha256: ['数据集 SQL 指纹'],
  changedFieldCount: ['元数据有变化的字段数'],
  sqlLengthFrom: ['原 SQL 长度'],
  sqlLengthTo: ['新 SQL 长度'],
  datasetSqlSha256From: ['原数据集 SQL 指纹'],
  datasetSqlSha256To: ['新数据集 SQL 指纹'],
  fieldsAdded: ['新增字段数'],
  fieldsRemoved: ['移除字段数'],
  chartType: ['图表类型', chartType],
  datasetId: ['数据集 ID'],
  chartCount: ['图表数'],
  filterCount: ['筛选器数'],
  datasetIds: ['涉及的数据集 ID', list],
  cellCount: ['格子数'],
  visibilityFrom: ['原可见范围', enumText(REPORT_VISIBILITY_LABELS)],
  visibilityTo: ['新可见范围', enumText(REPORT_VISIBILITY_LABELS)],
  parameterNames: ['使用的参数', list],
  fileBytes: ['文件大小', byteSize],
  retentionDays: ['保留天数'],
  cutoff: ['截止时间（清理早于它的记录）', time],
  rowCount: ['到期行数'],
}

const visibilityText = enumText({ ...REPORT_VISIBILITY_LABELS, ALL_USERS: '所有人可见' })
const visibilityDetails = {
  visibilityFrom: ['原可见范围', visibilityText],
  visibilityTo: ['新可见范围', visibilityText],
} as const

/** Action-specific overrides when two audit actions share a detail key with different meanings. */
const ACTION_DETAIL_OVERRIDES: Readonly<
  Partial<Record<AuditAction, Readonly<Record<string, readonly [label: string, format?: Format]>>>>
> = {
  CHART_VISIBILITY_CHANGED: visibilityDetails,
  DASHBOARD_VISIBILITY_CHANGED: visibilityDetails,
  REPORT_VISIBILITY_CHANGED: visibilityDetails,
  CHART_EXPORTED: {
    rowCount: ['行数'],
    columnCount: ['列数'],
    dashboardId: ['仪表盘 ID'],
    dashboardName: ['仪表盘名称'],
    filterIds: ['生效的筛选器 ID', list],
    crossFilterChartIds: ['生效的联动来源图 ID', list],
  },
  REPORT_EXPORTED: {
    rowCount: ['行数'],
    columnCount: ['列数'],
  },
}

export interface DetailRow {
  key: string
  label: string
  value: string
}

/** `details` as text rows, in the order received. Unknown keys and values are shown as they are. */
export function detailRows(details: Readonly<Record<string, unknown>>, action?: string): DetailRow[] {
  const overrides =
    action && Object.hasOwn(ACTION_DETAIL_OVERRIDES, action)
      ? ACTION_DETAIL_OVERRIDES[action as AuditAction]
      : undefined
  return Object.entries(details).map(([key, value]) => {
    const entry =
      overrides && Object.hasOwn(overrides, key)
        ? overrides[key]
        : Object.hasOwn(DETAILS, key)
          ? DETAILS[key]
          : undefined
    const [label, format = rawText] = entry ?? [key]
    return { key, label, value: format(value) }
  })
}
