// Chinese labels and actionable fix instructions for every `ReportInvalidReason` and
// `ReportDataInvalidDetails['reason']` defined in `docs/03-设计/openapi.yaml`.
// Future reasons added by newer backends gracefully fall back to the server-provided `message`.
import type { ReportDataInvalidDetails, ReportInvalidReason, ReportProblem, ReportTemplate } from '../api/types'
import { conditionPlace } from './conditionOps'
import { axisOfExpand, cellLabel, declaredParent, findCellById, PARENT_LABELS } from './gridModel'
import { cellRange, rangeLabel } from './mergeOps'
import { blockLinesText, type TemplateParentAnalysis } from './parents'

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
    advice: '请检查来源名称、文字内容和公式（不能含空字符）及格子必填项是否完整且格式正确；检查字号（6～72 磅）、颜色（#RRGGBB）和边框；再看「页面设置」里的边距，以及重复的表头行是否超过 10 行。',
  },
  DUPLICATE: {
    label: '存在重复配置',
    advice: '请检查来源名称、参数名称、格子位置（含合并范围）、明细排序键，或同一来源对同一个分组格的关联是否重复，删掉重复项后重试。',
  },
  OUT_OF_GRID: {
    label: '格子超出网格范围',
    advice: '请扩大模板的行数或列数，或将超出范围的格子、合并范围移回网格内。',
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
    advice: '引用的字段不在当前数据集中，请在筛选条件、绑定格、排序键或来源关联中重新选择有效字段。',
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
    advice: '分组格要设为「向下扩展」或「向右扩展」，明细格只能「向下扩展」，取值格、汇总格、公式格和文字格必须设为「不扩展」。',
  },
  SORT_REQUIRED: {
    label: '明细格缺少排序键',
    advice: '明细格（DETAIL）必须配置 1～3 个排序键以保证行顺序稳定，请在右侧面板添加排序键。',
  },
  CROSS_PARENT: {
    label: '跨方向父格或扩展块冲突',
    advice:
      '向下扩展的格子和明细行里的取值格不能有上父格，也不能放在向右扩展块占的列里，请移到这些列以外；向右扩展的格子不能有左父格，也不能放在向下扩展块占的行里，请移到这些行以外。',
  },
  PARENT_CYCLE: {
    label: '父格形成循环引用',
    advice: '格子的左父格、上父格不能直接或间接指向自己，请将成环格子的父格改回「自动」或改为更外层的扩展格。',
  },
  PARENT_DIRECTION: {
    label: '父格的扩展方向不对',
    advice: '左父格只能是向下扩展的分组格或明细格，上父格只能是向右扩展的分组格，请改选父格或改回「自动」。',
  },
  UNDER_DETAIL: {
    label: '明细格下不能再放分组、明细或汇总',
    advice: '明细格下面只能放同一来源的取值格（VALUE）、公式格或文字格，请改为取值格或将其左父格改到明细格之外的分组格。',
  },
  MERGE_CROSSES_BLOCK: {
    label: '合并格跨过扩展块边界',
    advice: '合并格不能只占扩展块的一部分，请让合并范围包含整个块，或完全放在块里，或完全移到块外。',
  },
  PARENT_REQUIRED: {
    label: '扩展块内的格子缺少父格',
    advice: '该绑定格或公式格位于某个扩展块占的行（列）里，却不随它重复，请手动指定左父格（上父格），或移到这些行（列）以外。',
  },
  BLOCKS_OVERLAP: {
    label: '扩展块占的行或列部分重叠',
    advice: '父格相同、方向相同的两个扩展块，占的模板行（向右扩展的看列）不能部分重叠或相互包含；如需并排，请让两块占相同的行（列），短的一块可用空文字格补齐并挂到该块的扩展格下；否则请放到不同的行（列）。',
  },
  CELLS_OVERLAP: {
    label: '格子展开后位置重叠',
    advice: '两个格子展开后可能落到同一行同一列，请调整其中一格的左父格、上父格（如改到正确的分组格）或移到其他行/列。',
  },
  LINK_INVALID: {
    label: '来源关联指向的格子不对',
    advice: '来源关联只能对上别的来源的分组格，请重新选择分组格，或删掉这条关联。',
  },
  FORMULA_SYNTAX: {
    label: '公式写法有误',
    advice: '请按错误说明里的位置，检查括号和引号是否成对、函数名和参数是否正确；公式最多 500 个字符，最多嵌套 20 层。',
  },
  REFERENCE_NOT_FOUND: {
    label: '公式引用的格子不存在',
    advice: '公式引用的格子已被删除，请在公式里改为引用其他格子，或去掉这个引用。',
  },
  LINK_TYPE_MISMATCH: {
    label: '关联字段的类型不同',
    advice: '关联的字段要和分组格的字段类型相同（日期和日期时间也算不同），请改选同类型的字段。',
  },
  LINK_MISSING: {
    label: '缺少来源关联',
    advice: '该格子随别的来源的分组格重复，请指定它的来源用哪个字段对上那个分组格，有多级分组时每一级都要指定；不需要按那个分组分开时，请把格子移到分组占的行（列）以外。',
  },
  FORMULA_CYCLE: {
    label: '公式循环引用',
    advice: '几个公式互相引用，或公式引用了自己，算不出结果。请修改其中一个公式，不要再引用回来。',
  },
  REFERENCE_AMBIGUOUS: {
    label: '引用的格子不止一份',
    advice: '被引用的格子在当前范围里会重复出现，不知道取哪一份。请用 SUM 等函数汇总它，或让公式格和它跟随同样的父格。',
  },
  ONLY_ONE_COPY: {
    label: '汇总的格子只有一份',
    advice: '被汇总的格子在当前范围里只有一份，汇总出来还是它自己（用来算占比会永远是 100%）。算占比请除以小计格、合计格，或在函数里加 ALL，如 SUM(C3, ALL)；已经写了 ALL 的，请直接引用这个格子。',
  },
  DIRECTION_REQUIRED: {
    label: '没有写沿哪个方向取',
    advice: '被引用的格子既向下又向右展开，请在函数里写明沿哪个扩展格往前取或累计，如 PREV_PERIOD(C3, A3)。',
  },
  DIRECTION_INVALID: {
    label: '方向写得不对',
    advice: '方向只能写被引用格子最近的那个左父格或上父格，它自己能扩展时就写它自己。被引用的格子不随任何格子重复时，没有上一份可取，请直接引用它。',
  },
  PERIOD_REQUIRED: {
    label: '取上一期只能沿日期分组',
    advice: 'PREV_PERIOD 按日期往前找，方向必须是设了时间粒度的日期分组格；要取排在前面的一份，请改用 PREV_ROW。',
  },
  USE_PREV_PERIOD: {
    label: '日期分组要用 PREV_PERIOD',
    advice: 'PREV_ROW 只取排在前面的一份，中间缺一个月就会取错。沿日期分组取上一期，请改用 PREV_PERIOD。',
  },
  RUNNING_DESC: {
    label: '日期降序时不能累计',
    advice: '日期分组是降序，会从最晚的一期开始累计。请把这个分组格改为升序，或不用 RUNNING。',
  },
  TYPE_MISMATCH: {
    label: '公式里的数据类型不对',
    advice: '加减乘除和求和只能用数字，比较的两边、IFNULL 的两个值、IF 的两个结果要是同一种类型，IF 的条件要是比较或“是 / 否”，也不能引用文字格。请按错误说明修改公式。',
  },
  NOT_SUMMABLE: {
    label: '这些值不能逐行相加',
    advice: '去重计数、平均、最大、最小、占比逐行相加会算错，请改用汇总格直接从数据里算。相加减的两边可能有一边没有数据时，请把没有数据的当作 0，如 IFNULL(C3, 0) - IFNULL(D3, 0)。',
  },
  HEADER_ROWS_INVALID: {
    label: '重复的表头行不能用',
    advice: '这几行里有会向下展开的行，或有合并格一部分在外面。换成上面固定的几行，或拆分合并格。',
  },
  TOO_MANY_CONDITIONS: {
    label: '条件格式太多',
    advice: '一个格子最多 5 条条件，整份报表最多 500 条，请删掉多余的条件。',
  },
  CONDITION_NOT_ALLOWED: {
    label: '这种格子不能设条件格式',
    advice: '只有数字格和文字格能设条件格式，日期、日期时间和“是 / 否”的格子不能，请删掉这个格子的条件。',
  },
  CONDITION_OPERATOR_NOT_ALLOWED: {
    label: '条件的比较方式与格子类型不符',
    advice: '数字格不能用「包含」「不包含」；文字格只能用「等于」「不等于」「包含」「不包含」「为空」「不为空」。请改选比较方式。',
  },
  CONDITION_VALUE_INVALID: {
    label: '条件值不对',
    advice: '「介于」要填 2 个值且前一个不能大于后一个，「为空」「不为空」不填值，其余填 1 个。数字格填数字，最多 8 位小数，带小数的最多 15 位有效数字；文字格填文字，不能留空，要找空的格子请用「为空」。',
  },
}

export const REPORT_DATA_INVALID_REASON_ADVICE: Readonly<
  Record<ReportDataInvalidDetails['reason'], ReportReasonAdvice>
> = {
  VALUE_NOT_UNIQUE: {
    label: '取值格在同一组内有多个不同值',
    advice: '取值格（VALUE）要求在当前父格范围内只有一个唯一值；请将该格改为「分组」或「汇总」，或将其挂到更细的明细格下。',
  },
  KEY_COLLATION_MISMATCH: {
    label: '关联字段的排序规则不同',
    advice: '用来关联的文字字段在数据库里的排序规则或类型不同（如一个区分大小写、一个不区分），对不对得上没有统一的标准。请联系管理员把它们改成一致，或换一个字段关联。',
  },
  KEY_AMBIGUOUS: {
    label: '关联的值对应不止一个分组',
    advice: '这个来源里有几个分组显示为同一个值，不知道该对上哪一个，请换一个字段关联。',
  },
  FORMULA_OVERFLOW: {
    label: '公式结果太大',
    advice: '公式算出的数超出了能处理的范围，请检查公式，如是否连续相乘，或除以了很小的数。',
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

/**
 * The same for one problem. Where the fix is to move the cell out of a block of the other cell, or to follow it,
 * says which rows or columns the block takes now (PRD US-96).
 */
export function getProblemAdvice(
  problem: ReportProblem,
  template: ReportTemplate,
  analysis: TemplateParentAnalysis,
): ReportReasonAdvice {
  if (problem.reason === 'OUT_OF_GRID' && problem.path === 'page.headerRows.to') {
    return {
      label: '重复表头超出模板范围',
      advice: '请在「页面设置」里将重复表头的结束行改到模板范围内，或增加模板行数。',
    }
  }
  if (problem.reason === 'INVALID_STRUCTURE' && conditionPlace(problem)) {
    return {
      label: '条件格式有误',
      advice: '每条条件的字色、底色、加粗至少设一样，颜色写成 #RRGGBB；条件值是文字时不超过 1000 个字符，不能含空字符。',
    }
  }
  const general = getInvalidReasonAdvice(problem.reason)
  const cell = problem.cellId ? findCellById(template, problem.cellId) : undefined
  const related = problem.relatedCellId ? findCellById(template, problem.relatedCellId) : undefined
  if (!cell || !related) return general
  const name = rangeLabel(cellRange(cell))

  if (problem.reason === 'CROSS_PARENT') {
    const ownAxis = axisOfExpand(cell.expand) ?? 'left' // without expansion it is a VALUE below a DETAIL
    const crossAxis = ownAxis === 'left' ? 'up' : 'left'
    if (declaredParent(cell, crossAxis)?.mode === 'CELL') {
      return { ...general, advice: `${name} 只能有${PARENT_LABELS[ownAxis]}，请把它的${PARENT_LABELS[crossAxis]}改回「自动」。` }
    }
  }

  const axis = axisOfExpand(related.expand)
  const block = axis && analysis.blocks[axis].find((b) => b.expander.id === related.id)
  if (!axis || !block) return general
  const lines = `${axis === 'up' ? ' ' : ''}${blockLinesText(axis, block)}`
  const where = `${cellLabel(related.row, related.column)} ${axis === 'left' ? '向下' : '向右'}展开的块占${lines}`
  switch (problem.reason) {
    case 'CROSS_PARENT':
      return { ...general, advice: `${where}，请把 ${name} 移到${lines}以外。` }
    case 'MERGE_CROSSES_BLOCK':
      return { ...general, advice: `${where}，请让 ${name} 的合并范围包含${lines}的全部，或都在其中，或移到外面。` }
    case 'PARENT_REQUIRED':
      return { ...general, advice: `${where}，请给 ${name} 指定这个块里的${PARENT_LABELS[axis]}，或把它移到${lines}以外。` }
    default:
      return general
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
