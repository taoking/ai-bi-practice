# 报表模板样例

前后端共用的报表模板样例（#530、#557，[CR-008](../../06-变更/CR-008-单元格级报表.md) §3.5）。规则见 [openapi.yaml](../openapi.yaml) 的 `ReportTemplate`，实现见[架构](../架构.md) §2.15。和图表规格的 [spec-samples](../spec-samples/README.md) 分开放，因为那个目录会被图表的测试和 CI 整个读一遍。

| 目录 | 格式 | 测试要断言什么 |
|---|---|---|
| `dataset-fixture.json` | 样例引用的数据集和字段 | 后端单测当 `DatasetLookup`，前端单测当字段列表；接数据库的测试按 `columnName` 换成真实的字段 ID |
| `valid/` | `{ description, availableFrom, expect, template }` | 检查通过；算出的左父格等于 `expect.leftParents`；有 `expect.upParents` 时上父格等于它；有 `expect.datasetIds` 时涉及数据集集合等于它；接数据库时，查询条数、结果行列数和数字等于 `expect` 里的其他键 |
| `planned/` | 同上，另有 `notYet` | **现在必须被拒绝**，原因码 `INVALID_STRUCTURE`。到 `availableFrom` 那个 Sprint，由契约单改成定稿的写法，移到 `valid/` |
| `invalid/` | `{ description, availableFrom?, expect: { reason, cellId, relatedCellId, sourceId }, template }` | 每个文件只有一个问题，`details.problems` 恰好一项，`reason`、`cellId`、`relatedCellId`、`sourceId` 与 `expect` 相同；`expect` 里没写的键不断言。未写 `availableFrom` 的默认为 1 |

- `expect` 里的 `A3` 是格子的位置（手动合并格按左上角算），对应的格子 ID 是 `c-a3`。ID 只是这么取名，程序不能从 ID 反推位置。
- `expect.once`：纵向只出现一次的文字格 → 另一个格子，两者的第一份在同一结果行。
- `expect.upOnce`：横向只出现一次的文字格 → 另一个格子，两者的第一份在同一结果列。
- `expect.leftParents` / `expect.upParents`：列出每个格子算出来的左父格 / 上父格，`null` 是“无”。前端（`report/parents.ts`）和后端（`report.template.Parents`）各有一份默认父格算法，都用它们核对。命名沿用模板字段 `leftParent` / `upParent`（与 `openapi.yaml` 一致）。
- `expect.datasetIds`：升序排列的报表涉及数据集 ID（`TemplateUsage.datasetIds`，含来源数据集与参数候选值数据集）。
- `availableFrom`：样例对应功能落地的 Sprint 编号（1、2、3）。在契约单（如 #557）合入后、对应实现单合入前，前后端样例测试按当前已实现的 `availableFrom` 上限过滤（如 Sprint 2 占位阶段先跑 `availableFrom <= 1`，R-14/R-17/R-20 实现完成后改为 `availableFrom <= 2`）。
- 行数、金额用示例库算过（2026-12-25），与 CR-008 §3.5 一致。

## 四张表样

| 表样 | 文件 | 从哪个 Sprint 起可用 | 现在缺什么 |
|---|---|---|---|
| T1 分组明细带小计 | `valid/t1-group-detail-subtotal.json`、`valid/t1-with-parameter.json` | 1（写死条件）；2（参数 + 标题插参） | — |
| T2 行列双向交叉 | `valid/t2-crosstab.json` | 2（已从 `planned/` 定稿移入） | — |
| T3 多个来源，环比、占比 | `planned/t3-multi-source.json` | 3 | 第 2 个来源、`links`、公式 |
| T4 一页经营月报 | `planned/t4-monthly-page.json` | 3 | 公式。去掉 `C3`、`D3`、`H3` 三格后现在就能用 |

四张都写全了标题、表头、“小计”“总计”的文字格，测试不能省略它们：“小计”要在每一组都出现，靠的是文字格的默认父格。

`planned/` 里 `links`、`FORMULA` 的写法是**草案**，只用来说明现在的格式留得下，以后续 Sprint 的契约为准。公式里的 `{c-b3}` 是按格子 ID 引用，界面上显示 `B3`。

## Sprint 2 新增样例一览（#557）

- **`valid/`（`availableFrom: 2`，共 6 个）**：
  - `t2-crosstab.json`：T2 双向交叉表（`expand: RIGHT`、默认 `upParent`、`A1:D1` 标题合并，6 条查询、24 行 × 11 列、总计 `7802233.5`）。
  - `t1-with-parameter.json`：T1 改用 `MONTH` 与 `SINGLE_SELECT` 参数，区域候选值取自 `regions`（验证 `datasetIds: [1, 2]`），标题用 `parts` 插入参数。
  - `t2-with-text-and-submetrics.json`：CR-008 §3.4 横向文字格正反例（`C2` 跨两列，`D3` 跟随 `D4` 的上父格 `C2`，`D1`、`D7` 上父格为无且横向只出现一次）。
  - `t2-below-category-block.json`：CR-008 §3.4 正例（T2 下方 `A7`/`B7` 放品类块，在 `C2` 扩展列之外）。
  - `manual-merge-and-styles.json`：手动合并表头（`rowSpan`/`columnSpan`）、`columnWidths`、数字格式（`INTEGER`/`DECIMAL`/`PERCENT`）与对齐样式。
  - `parameter-date-offset.json`：`MONTH` 参数加 `dateOffset`（减 1 月）及 `RELATIVE` 默认值、`MULTI_SELECT` 参数。
- **`invalid/`（`availableFrom: 2`，共 15 个）**：
  - 跨方向与横向规则：`cross-parent-down-in-right-block`（CR-008 `C7`）、`cross-parent-right-in-down-block`（CR-008 `B3`）、`cross-parent-explicit-up-on-down`、`cross-parent-detail-value-up`、`expand-right-on-detail`、`up-parent-direction`、`parent-required-under-right-block`、`blocks-overlap-horizontal`。
  - 手动合并格：`merge-crosses-block`（部分跨块 → `MERGE_CROSSES_BLOCK`）、`merge-cells-duplicate`（矩形重叠 → `DUPLICATE`）。
  - 参数与偏移：`parameter-not-found`、`parameter-type-mismatch`、`offset-not-allowed`。
  - 列宽与数字格式：`column-width-out-of-range`（结构校验拒绝）、`number-format-decimals-on-integer`（解析校验拒绝）。

## 检查过什么

- 2026-12-25（#530）：用 ajv（JSON Schema 2020-12）对照 Sprint 1 `ReportTemplate` 核对全量正反例与 `planned/`。
- 2026-12-26（#557）：用 ajv（JSON Schema 2020-12）对照 Sprint 2 `ReportTemplate` 校验全部样例：
  - `valid/`（13 个）：全部通过 JSON Schema；
  - `planned/`（2 个：`t3-multi-source`、`t4-monthly-page`）：全部被 JSON Schema 拒绝；
  - `invalid/`（40 个）：`version`、`unknown-field`、`two-sources`、`column-width-out-of-range` 由 JSON Schema 结构校验直接拒绝；其余 36 个（含 `*-nul`、`number-format-decimals-on-integer` 及全部语义反例）通过 JSON Schema，由 `TemplateParser` / `TemplateValidator` 按 `expect.reason` 拒绝。

改规则先改样例；样例属于契约，改动走契约 PR（章程 §8）。
