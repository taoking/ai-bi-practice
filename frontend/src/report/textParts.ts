// Reading `parts` of a TEXT cell (openapi.yaml `ReportTextContent`). Apart from parameterOps.ts so that
// gridModel.ts can use it without an import cycle. Tolerates malformed templates shown read-only.
import type { ReportTemplate, ReportTextPart } from '../api/types'

/** The parts of a cell content; `[]` for plain text and for other kinds of cells. */
export function textPartsOf(content: unknown): readonly ReportTextPart[] {
  if (typeof content !== 'object' || content === null) return []
  const { type, parts } = content as { type?: unknown; parts?: unknown }
  if (type !== 'TEXT' || !Array.isArray(parts)) return []
  return parts.filter((p): p is ReportTextPart => typeof p === 'object' && p !== null)
}

/** One line for the designer, parameters by name in braces: `{区域} {月份} 订单明细`. */
export function formatTextParts(parts: readonly ReportTextPart[], template: ReportTemplate | undefined): string {
  const parameters: unknown = template?.parameters
  const names = new Map<string, string>()
  if (Array.isArray(parameters)) {
    for (const p of parameters as Array<{ id?: unknown; name?: unknown } | null>) {
      if (typeof p?.id === 'string' && typeof p.name === 'string') names.set(p.id, p.name)
    }
  }
  return parts
    .map((p) => (p.type === 'PARAMETER' ? `{${names.get(p.parameterId) ?? `缺失参数 ${p.parameterId}`}}` : (p.text ?? '')))
    .join('')
}
