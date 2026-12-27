# 报表模板样例

前后端共用的报表模板样例（#530、#557、#587，[CR-008](../../06-变更/CR-008-单元格级报表.md) §3.5）。规则见 [openapi.yaml](../openapi.yaml) 的 `ReportTemplate`，实现见[架构](../架构.md) §2.15。和图表规格的 [spec-samples](../spec-samples/README.md) 分开放，因为那个目录会被图表的测试和 CI 整个读一遍。

| 目录 | 格式 | 测试要断言什么 |
|---|---|---|
| `dataset-fixture.json` | 样例引用的数据集和字段；`datasourceId` 不同的是两个数据源 | 后端单测当 `DatasetLookup`，前端单测当字段列表；接数据库的测试按 `columnName` 换成真实的字段 ID |
| `valid/` | `{ description, availableFrom, requires?, expect, template }` | 检查通过；算出的左父格等于 `expect.leftParents`；有 `expect.upParents` 时上父格等于它；有 `expect.datasetIds` 时涉及数据集集合等于它；接数据库时，查询条数、结果行列数和数字等于 `expect` 里的其他键 |
| `invalid/` | `{ description, availableFrom?, requires?, expect: { reason, cellId, relatedCellId, sourceId, path }, template }` | 每个文件只有一个问题，`details.problems` 恰好一项，`reason`、`cellId`、`relatedCellId`、`sourceId`、`path` 与 `expect` 相同；`expect` 里没写的键不断言。未写 `availableFrom` 的默认为 1 |
| `formulas.json` | `{ requires, cells, valid: [{ expression, display, tree }], invalid: [{ expression, why }] }` | 公式语法。前后端各自的解析器：`valid` 解析出 `tree`，`invalid` 全部报 `FORMULA_SYNTAX`；前端另核对 `expression` 和 `display` 能互相转换（`cells` 给出位置） |

- `expect` 里的 `A3` 是格子的位置（手动合并格按左上角算），对应的格子 ID 是 `c-a3`。ID 只是这么取名，程序不能从 ID 反推位置。
- `expect.once`：纵向只出现一次的文字格 → 另一个格子，两者的第一份在同一结果行。
- `expect.upOnce`：横向只出现一次的文字格 → 另一个格子，两者的第一份在同一结果列。
- `expect.leftParents` / `expect.upParents`：列出每个格子算出来的左父格 / 上父格，`null` 是“无”。前端（`report/parents.ts`）和后端（`report.template.Parents`）各有一份默认父格算法，都用它们核对。命名沿用模板字段 `leftParent` / `upParent`（与 `openapi.yaml` 一致）。
- `expect.datasetIds`：升序排列的报表涉及数据集 ID（`TemplateUsage.datasetIds`，含来源数据集与参数候选值数据集）。
- `availableFrom`：样例对应功能落地的 Sprint 编号（1、2、3）。在契约单（如 #557）合入后、对应实现单合入前，前后端样例测试按当前已实现的范围过滤：Sprint 2 及以前按 `availableFrom` 上限，Sprint 3 再加 `requires`。
- `requires`（Sprint 3 起）：样例用到的功能，`LINKS`（多个来源、`links`）、`FORMULA`。Sprint 3 分几单做，测试只跑 `requires` 全部实现了的；没写等于空。没实现的 `valid/` 样例现在必须被拒绝，原因码 `INVALID_STRUCTURE`，前端判为只读。
- Sprint 3 的正例里的数字，`null` 是空值，日期写成 `YYYY-MM-DD`，按契约舍入到最多 8 位小数：
  - `cells`：只有一份的格子 → 值。
  - `rows`：分组格 → 它的值 → 同一行其他格子的值。空的分组值写成空串键 `""`。**按值找行，不按先后**，因为中文的排序三种数据库不同。
  - `copies`：几行，每行给出几个格子的值，同时满足的那一行必须存在。
  - `firstRow`：展开后的第一行里，格子从左到右前几份的值。
  - `sums`：格子各份之和。
  - `notices`：按顺序的提示，`sourceId`、组数 `groups`、关联字段的列名 `fields`、`values`（先后不比）；没写的键不断言。空数组表示没有提示。
  - `_note` 只给人看。
- 行数、金额用示例库算过（2026-12-25；Sprint 3 的 2026-12-27 在 PostgreSQL 上算，其他两库由 #590、#591、#594 核对），与 CR-008 §3.5、§5.4、§5.5 一致。

## 四张表样

| 表样 | 文件 | 从哪个 Sprint 起可用 |
|---|---|---|
| T1 分组明细带小计 | `valid/t1-group-detail-subtotal.json`、`valid/t1-with-parameter.json` | 1（写死条件）；2（参数 + 标题插参） |
| T2 行列双向交叉 | `valid/t2-crosstab.json` | 2 |
| T3 多个来源，环比、占比 | `valid/t3-multi-source.json` | 3 |
| T4 一页经营月报 | `valid/t4-monthly-page.json` | 3 |

四张都写全了标题、表头、“小计”“总计”的文字格，测试不能省略它们：“小计”要在每一组都出现，靠的是文字格的默认父格。

公式里的 `{c-b3}` 是按格子 ID 引用，界面上显示 `B3`。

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

## Sprint 3 新增样例一览（#587）

- **`valid/`（13 个）**：T3、T4；
  - 只用 `LINKS`：`links-two-levels-unmatched`（CR-008 §5.4 必测反例，4 组对不上）、`links-null-group`、`links-side-by-side-blocks`（并排两块两条提示）、`links-cross-datasource`；
  - 两者都用：`links-one-level-unmatched`（占比之和小于 100%）、`formula-increment-with-ifnull`（CR-008 §5.5.4，−46,844.90）；
  - 只用 `FORMULA`：`formula-two-level-totals`、`formula-crosstab-prev-period`、`formula-year-over-year`、`formula-missing-month`、`formula-detail-rows`。
- **`invalid/`（46 个，另把 `two-sources` 换成 `too-many-sources`）**：新增的 15 个原因码每个至少一例，CR-008 §5.4、§5.5 的保存时反例全部在内；另有 `link-duplicate`、`link-field-not-found`、`formula-expand`、`formula-parent-required`、`formula-nul`、`under-detail-other-source`，核对原有原因码对新写法也有效。
- 关联来源的 `VALUE` 不唯一（只有表里显示了那一份才报错）、大小写混写（含跨数据源的 `SIMILAR_GROUPS` 提示）、排序规则不同、`KEY_AMBIGUOUS`、`FORMULA_OVERFLOW` 要专门的数据，不写成样例，由 #589～#591 的集成测试造数据（[架构](../架构.md) §2.6.7、§2.15.10、§2.15.11）。

## 检查过什么

- 2026-12-25（#530）：用 ajv（JSON Schema 2020-12）对照 Sprint 1 `ReportTemplate` 核对全量正反例与 `planned/`。
- 2026-12-26（#557）：用 ajv（JSON Schema 2020-12）对照 Sprint 2 `ReportTemplate` 校验全部样例：
  - `valid/`（13 个）：全部通过 JSON Schema；
  - `planned/`（目录已在 #587 删除；2 个：`t3-multi-source`、`t4-monthly-page`）：全部被 JSON Schema 拒绝；
  - `invalid/`（40 个）：`version`、`unknown-field`、`two-sources`、`column-width-out-of-range` 由 JSON Schema 结构校验直接拒绝；其余 36 个（含 `*-nul`、`number-format-decimals-on-integer` 及全部语义反例）通过 JSON Schema，由 `TemplateParser` / `TemplateValidator` 按 `expect.reason` 拒绝。
- 2026-12-27（#587）：用 ajv（JSON Schema 2020-12）对照 Sprint 3 `ReportTemplate`：`valid/` 26 个全部通过；`invalid/` 86 个里，`version`、`unknown-field`、`too-many-sources`、`column-width-out-of-range` 由结构校验拒绝，其余 82 个通过，由程序按 `expect.reason` 拒绝。另用一次性的参考脚本（没有入库）核对了 Sprint 3 的 60 个新样例和 `formulas.json`：父格、查询条数、原因码、格子和 `relatedCellId` 都与 `expect` 一致，每个反例只有一个问题；旧正例在新规则下查询条数不变。
- 2026-12-27（#590）：只用 `LINKS` 的 4 个正例和去掉 `E3`、`F3`、`E4` 的 T3，在 PostgreSQL、MySQL、MariaDB 上各跑一遍（`ReportSourcesRenderIT`），数字和提示与 `expect` 一致。`formulas.json` 补了“空白”的正反例（`valid` 27 个、`invalid` 55 个），后端解析器全部通过。

改规则先改样例；样例属于契约，改动走契约 PR（章程 §8）。
