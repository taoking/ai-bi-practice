# 图表规格样例

前后端共用的"合法 / 非法规格"样例（[ADR-002](../../04-决策/ADR-002-查询IR只在后端.md)"后果"一节）。规则见 [openapi.yaml](../openapi.yaml) 里 `ChartSpec` 的 R1～R19，用法见[架构](../架构.md) §5.3。

- `dataset-fixture.json`：样例引用的数据集和字段（ID 101～108），以及 `maxRows`（对应 `BI_QUERY_MAX_ROWS` 的默认值）。
- `valid/*.json`：`{ description, spec }`，前后端校验都必须通过。
- `invalid/*.json`：`{ description, expect: { path, reason }, spec }`，每个文件只有一个问题；后端必须报出完全相同的 `path` 和 `reason`，前端报出的第一个问题与之相同。文件名以规则编号开头。
- `order/*.json`：报错顺序样例，格式同 `invalid/`，但每个文件**故意有两个问题**，`expect` 是按 R1→R19 先报的那个；后端必须报出它，前端报出的第一个问题与之相同。文件名以先报的规则编号开头。单独放一个目录，是因为 `invalid/` 要求每个文件只有一个问题（前端测试会检查）。现有四个：
  - `r01-version-before-structure`：`specVersion: 2`（R1）且缺少 `measures`（R2），固定 R1 先于 R2，防止后端先反序列化结构再查版本（#150）。
  - `r05-bar-count-before-aggregation`：柱状图的通道个数在 R5 查，先于 R6（与 `r14-table-type-before-count` 对照）。
  - `r14-table-type-before-count`：明细表的通道个数不在 R5 查，在 R15 的位置查，所以 R14（以及 R6～R13）先报。
  - `r12-pivot-six-sorts`：透视表的排序键超过 5 个时先报个数（`sorts`）。透视表最多 5 个维度，第 6 个键必然重复或不是已选维度，所以写不成只有一个问题的样例（#439）。

透视表（`PIVOT`）的样例由 #439 加入。前后端测试都按"所有类型都可用"来校验样例；`PIVOT` 是否已对用户开放，由后端 `QueryService` 和前端图表类型注册表另行判断。

用 ajv（JSON Schema 2020-12）对照 `ChartSpec` 检查过（2026-11-30，2026-12-04 补 #142、2026-12-06 补 #150、2026-12-23 补 #439 的样例后复查）：`valid/` 下的样例全部通过结构校验；`invalid/` 和 `order/` 下以 `r01-`、`r02-` 开头的样例被结构校验拒绝；其余 `invalid/`（R3～R19）和 `order/` 下的样例结构合法，要靠语义校验发现。例外是 `r17-too-many-filters`、`r12-too-many-sorts` 和 `r12-pivot-six-sorts`：它们也违反了 schema 里 `filters`、`sorts` 的 `maxItems`，但按 R2 的约定，数组长度的问题一律报对应规则的原因码（`VALUE_COUNT`、`SORT_KEY_INVALID`），不报 `INVALID_STRUCTURE`。所以后端的结构解析不要直接拿 JSON Schema 的报错当结果。

改规则先改样例；样例属于契约，改动走契约 PR（章程 §8）。
