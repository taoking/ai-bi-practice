// Chinese labels and actionable fix instructions for every `ReportInvalidReason` and
// `ReportDataInvalidDetails['reason']` defined in `docs/03-设计/openapi.yaml`.
// Future reasons added by newer backends gracefully fall back to the server-provided `message`.
import type { ReportDataInvalidDetails, ReportInvalidReason } from '../api/types'

export interface ReportReasonAdvice {
  /** Short Chinese category label for the reason code. */
  label: string
  /** Actionable Chinese guidance explaining how to fix the issue. */
  advice: string
}

/**
 * Exhaustive map covering every `ReportInvalidReason` in `openapi.yaml`.
 * TypeScript enforces completeness against generated `ReportInvalidReason`, and unit tests verify
 * parity directly against `docs/03-设计/openapi.yaml`.
 */
export const REPORT_INVALID_REASON_ADVICE: Readonly<Record<ReportInvalidReason, ReportReasonAdvice>> = {
  TEMPLATE_VERSION_UNSUPPORTED: {
    label: '模板版本不支持',
    advice: '当前前端仅支持版本 1 的报表模板，请升级系统或在支持的环境中编辑。',
  },
  INVALID_STRUCTURE: {
    label: '模板结构有误',
    advice: '请检查来源名称、文字内容（不能含空字符）及格子必填项是否完整且格式正确。',
  },
  DUPLICATE: {
    label: '存在重复配置',
    advice: '请检查来源名称、格子位置或明细排序键是否重复，删掉重复项后重试。',
  },
  OUT_OF_GRID: {
    label: '格子超出网格范围',
    advice: '请扩大模板的行数或列数，或将超出范围的格子移回网格内。',
  },
  SOURCE_NOT_FOUND: {
    label: '数据来源不存在',
    advice: '该格子引用的数据来源已被删除，请重新选择有效的数据来源或清空该格子。',
  },
  PARENT_NOT_FOUND: {
    label: '指定的父格不存在',
    advice: '该格子指定的父格已被删除，请将父格改回「自动」或重新选择其他扩展格。',
  },
  PARAMETER_NOT_FOUND: {
    label: '引用的参数不存在',
    advice: '筛选条件或文字格引用的参数已被删除，请重新选择有效参数或移除该引用。',
  },
  DATASET_NOT_FOUND: {
    label: '数据集不存在',
    advice: '数据来源关联的数据集已不存在，请在数据来源面板中重新选择可用数据集。',
  },
  FIELD_NOT_FOUND: {
    label: '字段不存在',
    advice: '引用的字段不在当前数据集中，请在筛选条件、绑定格或排序键中重新选择有效字段。',
  },
  FIELD_TYPE_UNSUPPORTED: {
    label: '字段类型不支持',
    advice: '报表不支持未知类型（UNKNOWN）的字段，请改用其他类型的字段。',
  },
  PARAMETER_TYPE_MISMATCH: {
    label: '参数类型不匹配',
    advice: '参数的候选项字段、默认值或所绑定的筛选字段类型不兼容，请检查参数类型、候选项来源和字段类型。',
  },
  OFFSET_NOT_ALLOWED: {
    label: '不允许设置该日期偏移',
    advice: '仅月份和日期范围参数支持日期偏移，且月份参数只能按月或按年偏移，请调整偏移单位或清除偏移。',
  },
  AGGREGATION_NOT_ALLOWED: {
    label: '汇总方式与字段类型不符',
    advice: '当前字段类型不支持该汇总方式（如文本字段不能求和），请改选该类型允许的汇总方式。',
  },
  GRAIN_REQUIRED: {
    label: '日期分组缺少时间粒度',
    advice: '日期或日期时间字段做分组时必须选择时间粒度（即使按天也要选「按日」）。',
  },
  TIME_GRAIN_NOT_ALLOWED: {
    label: '非日期字段不能设置时间粒度',
    advice: '只有日期或日期时间字段的分组格可以设置时间粒度，请清除该格子的时间粒度。',
  },
  OPERATOR_NOT_ALLOWED: {
    label: '筛选运算符不支持',
    advice: '该字段类型不支持所选的筛选运算符，请在数据来源的筛选条件中改选允许的运算符。',
  },
  VALUE_COUNT: {
    label: '筛选条件或值数量不对',
    advice: '请检查筛选条件数量（最多 20 条）以及每个条件的值个数（如「介于」需填 2 个值，「为空/不为空」不填值）。',
  },
  VALUE_TYPE_MISMATCH: {
    label: '筛选值类型不匹配',
    advice: '筛选条件输入的值与字段数据类型不一致（如数值字段填了文字或日期格式不对），请修改为正确格式。',
  },
  EXPAND_INVALID: {
    label: '扩展方向与取法不符',
    advice: '分组格和明细格必须设为「向下扩展」，取值格、汇总格和文字格必须设为「不扩展」。',
  },
  SORT_REQUIRED: {
    label: '明细格缺少排序键',
    advice: '明细格（DETAIL）必须配置 1～3 个排序键以保证行顺序稳定，请在右侧面板添加排序键。',
  },
  CROSS_PARENT: {
    label: '跨方向父格或扩展块冲突',
    advice: '扩展格和明细下的取值格不能挂到另一方向的父格，也不能落在另一方向扩展块占用的行或列内，请调整位置或父格。',
  },
  PARENT_CYCLE: {
    label: '左父格形成循环引用',
    advice: '格子的左父格不能直接或间接指向自己，请将成环格子的左父格改回「自动」或改为更外层的扩展格。',
  },
  PARENT_DIRECTION: {
    label: '左父格不是向下扩展格',
    advice: '左父格只能指向向下扩展的分组格或明细格，请修改左父格或改回「自动」。',
  },
  UNDER_DETAIL: {
    label: '明细格下不能再放分组、明细或汇总',
    advice: '明细格下面只能放同一来源的取值格（VALUE）或文字格，请改为取值格或将其左父格改到明细格之外的分组格。',
  },
  MERGE_CROSSES_BLOCK: {
    label: '合并格跨过扩展块边界',
    advice: '手动合并格不能与扩展块部分相交，请缩小合并范围使其完全落在块内，或调整到扩展块之外。',
  },
  PARENT_REQUIRED: {
    label: '扩展块内的绑定格缺少父格',
    advice: '该绑定格位于某个扩展块占的行内，却没有任何固定格，请手动指定它的左父格，或将该格移到扩展块之外的行。',
  },
  BLOCKS_OVERLAP: {
    label: '并排扩展块占的行数不一致',
    advice: '左父格相同的两个扩展块占用的模板行不能部分重叠或相互包含；如需左右并排，请让两块占相同的模板行（短的一块可用空文字格补齐并挂到该块父格下）。',
  },
  CELLS_OVERLAP: {
    label: '格子展开后位置重叠',
    advice: '两个格子展开后可能落到同一行同一列，请调整其中一格的左父格（如改到正确的分组格）或移到其他行/列。',
  },
}

export const REPORT_DATA_INVALID_REASON_ADVICE: Readonly<
  Record<ReportDataInvalidDetails['reason'], ReportReasonAdvice>
> = {
  VALUE_NOT_UNIQUE: {
    label: '取值格在同一组内有多个不同值',
    advice: '取值格（VALUE）要求在当前父格范围内只有一个唯一值；请将该格改为「分组」或「汇总」，或将其挂到更细的明细格下。',
  },
}

/** Looks up Chinese label & fix advice for a `ReportInvalidReason` (graceful fallback for unknown future codes). */
export function getInvalidReasonAdvice(reason: string): ReportReasonAdvice {
  if (Object.hasOwn(REPORT_INVALID_REASON_ADVICE, reason)) {
    return REPORT_INVALID_REASON_ADVICE[reason as ReportInvalidReason]
  }
  return {
    label: reason,
    advice: '请根据上方错误说明调整对应格子或数据来源的配置后重试。',
  }
}

/** Looks up Chinese label & fix advice for a `REPORT_DATA_INVALID` reason code. */
export function getDataInvalidReasonAdvice(reason: string): ReportReasonAdvice {
  if (Object.hasOwn(REPORT_DATA_INVALID_REASON_ADVICE, reason)) {
    return REPORT_DATA_INVALID_REASON_ADVICE[reason as ReportDataInvalidDetails['reason']]
  }
  return {
    label: reason,
    advice: '当前数据无法满足该格子的取值规则，请检查格子绑定方式或缩小筛选范围后重试。',
  }
}
