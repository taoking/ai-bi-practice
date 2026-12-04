# 图表规格样例

前后端共用的"合法 / 非法规格"样例（[ADR-002](../../04-决策/ADR-002-查询IR只在后端.md)"后果"一节）。规则见 [openapi.yaml](../openapi.yaml) 里 `ChartSpec` 的 R1～R19，用法见[架构](../架构.md) §5.3。

- `dataset-fixture.json`：样例引用的数据集和字段（ID 101～108），以及 `maxRows`（对应 `BI_QUERY_MAX_ROWS` 的默认值）。
- `valid/*.json`：`{ description, spec }`，前后端校验都必须通过。
- `invalid/*.json`：`{ description, expect: { path, reason }, spec }`，每个文件只有一个问题；后端必须报出完全相同的 `path` 和 `reason`，前端报出的第一个问题与之相同。文件名以规则编号开头。

用 ajv（JSON Schema 2020-12）对照 `ChartSpec` 检查过（2026-11-30）：`valid/` 下的样例全部通过结构校验；`invalid/` 下 R1、R2 的样例被结构校验拒绝；R3～R19 的样例结构合法，要靠语义校验发现。例外是 `r17-too-many-filters`：它也违反了 schema 里 `filters` 的 `maxItems: 20`，但按 R2 的约定，数组长度的问题一律报对应规则的原因码（这里是 `VALUE_COUNT`），不报 `INVALID_STRUCTURE`。所以后端的结构解析不要直接拿 JSON Schema 的报错当结果。

改规则先改样例；样例属于契约，改动走契约 PR（章程 §8）。
