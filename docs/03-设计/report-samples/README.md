# 报表模板样例

前后端共用的报表模板样例（#530，[CR-008](../../06-变更/CR-008-单元格级报表.md) §3.5）。规则见 [openapi.yaml](../openapi.yaml) 的 `ReportTemplate`，实现见[架构](../架构.md) §2.15。和图表规格的 [spec-samples](../spec-samples/README.md) 分开放，因为那个目录会被图表的测试和 CI 整个读一遍。

| 目录 | 格式 | 测试要断言什么 |
|---|---|---|
| `dataset-fixture.json` | 样例引用的数据集和字段 | 后端单测当 `DatasetLookup`，前端单测当字段列表；接数据库的测试按 `columnName` 换成真实的字段 ID |
| `valid/` | `{ description, availableFrom, expect, template }` | 检查通过；算出的左父格等于 `expect.leftParents`；接数据库时，查询条数、结果行列数和数字等于 `expect` 里的其他键 |
| `planned/` | 同上，另有 `notYet` | **现在必须被拒绝**，原因码 `INVALID_STRUCTURE`。到 `availableFrom` 那个 Sprint，由契约单改成定稿的写法，移到 `valid/` |
| `invalid/` | `{ description, expect: { reason, cellId, relatedCellId }, template }` | 每个文件只有一个问题，`details.problems` 恰好一项，`reason`、`cellId`、`relatedCellId` 与 `expect` 相同；`expect` 里没写的键不断言 |

- `expect` 里的 `A3` 是格子的位置，对应的格子 ID 是 `c-a3`。ID 只是这么取名，程序不能从 ID 反推位置。
- `expect.once`：只出现一次的文字格 → 另一个格子，两者的第一份在同一结果行。
- `expect.leftParents` 列出每个格子算出来的左父格，`null` 是“无”。前端和后端各有一份默认父格的算法，都用它核对。
- 行数、金额用示例库算过（2026-12-25），与 CR-008 §3.5 一致。

## 四张表样

| 表样 | 文件 | 从哪个 Sprint 起可用 | 现在缺什么 |
|---|---|---|---|
| T1 分组明细带小计 | `valid/t1-group-detail-subtotal.json` | 1，筛选条件写死；2 起月份可以换成参数 | — |
| T2 行列双向交叉 | `planned/t2-crosstab.json` | 2 | 向右扩展、上父格、标题的合并 |
| T3 多个来源，环比、占比 | `planned/t3-multi-source.json` | 3 | 第 2 个来源、`links`、公式 |
| T4 一页经营月报 | `planned/t4-monthly-page.json` | 3 | 公式。去掉 `C3`、`D3`、`H3` 三格后现在就能用 |

四张都写全了标题、表头、“小计”“总计”的文字格，测试不能省略它们：“小计”要在每一组都出现，靠的是文字格的默认父格。

`planned/` 里 `expand: RIGHT`、`columnSpan`、`links`、`FORMULA` 的写法是**草案**，只用来说明现在的格式留得下，以后续 Sprint 的契约为准。公式里的 `{c-b3}` 是按格子 ID 引用，界面上显示 `B3`。

## 检查过什么

2026-12-25 用 ajv（JSON Schema 2020-12）对照 `ReportTemplate`：`valid/` 全部通过，`planned/` 全部被拒绝；`invalid/` 里只有 `version`、`unknown-field`、`two-sources` 被结构检查拒绝，其余要靠语义检查（含 NUL 的三个也是，契约只在说明里写）。另外照 `ReportTemplate` 的文字写了一个一次性的校验脚本，`valid/`、`invalid/` 的结果与 `expect` 相同。PR #539 评审后加的 6 个（`t1-text-once`、`t1-no-data`、三个 `*-nul`、`parent-required-nested`）没有经过那个脚本：前两个用布局模拟核对了行数和 `F4` 的位置，后四个只对照规则推过。

改规则先改样例；样例属于契约，改动走契约 PR（章程 §8）。
