# 进度

新会话接手：在本目录启动，先读本文件和 [CLAUDE.md](CLAUDE.md)，再 `gh issue list` / `gh pr list` 看看板。

## 当前状态
- 阶段：**F 变更与演进 · v1.4.0 已发布，下一个版本 v2.0（单元格级报表），Sprint 1～3 G3 ✅，Sprint 4（版面、打印、易用，#600、#608～#618）进行中**（共 6 个 Sprint）。
- **v1.4.0 于 2026-12-25 发布**（提交 `23e62dd`，tag + [GitHub Release](https://github.com/taoking/ai-bi-practice/releases/tag/v1.4.0)，不推镜像）：数据源使用授权（[CR-007](docs/06-变更/CR-007-资源级授权.md)），14 张子单、13.5 当量。#478、#524 和 Milestone `v1.4` 已关闭。内容见 [CHANGELOG](CHANGELOG.md)，过程、代做的决策和发布验证见 [v1.4 Sprint 1](docs/05-迭代/v1.4-Sprint-1.md)。
- **产品负责人 2026-12-24 授权**：四项待定都按推荐，其余由统筹者全权决定，可以新开 Sprint；收尾时列出代做的决策和还要产品负责人决定的事项，见下面。
- **演示环境**：本机 `aibi`（`http://localhost:18100`）2026-12-25 升到 v1.4.0，73 组取数结果前后一致，两个演示数据源保持“所有编辑者可用”；现在停着（2026-12-27 起），在仓库根执行 `docker compose start` 启动。备份在仓库外的 `../backups/`（`aibi-20261225-pre-v1.4.0/`、`aibi-20261224-pre-v1.3.0/`、`aibi-20261223-pre-v1.2.0/`、`aibi-20261222-pre-v1.1.0/`，含 `.env`）。演示用户的密码在本机 `.env` 的 `DEMO_USER_PASSWORD`；演示数据由 `scripts/seed_demo.py` 建立，见[用户手册](docs/08-用户手册.md) §10。

## 阶段进度
| 阶段 | 内容 | 状态 |
|---|---|---|
| A 立项 | 章程、CLAUDE.md、5 个 agent 定义、settings、PR/issue 模板、CI 骨架、GitHub 仓库、标签 | ✅ 2026-11-30（CI 绿；三个 issue 模板已被识别；仓库公开 + 分支保护 + review-gate） |
| B 方案探索 | 全量功能清单、方案选项对比、取舍与版本方案 + 评审意见 | ✅ 2026-11-30（PR #7，评审三轮：必须 3 → 2 → 0） |
| G1 | 取舍定版本 | ✅ 2026-11-30（10 题全选推荐：标准版 + 砍线，上限 6 个 Sprint） |
| C 设计 | PRD、架构、数据模型、openapi.yaml、ADR | ✅ 2026-11-30（PR #13 评审 4 轮；PR #18 评审 2 轮） |
| G2 | 设计评审 | ✅ 2026-11-30（通过，遗留 #19） |
| D Sprint | 见 docs/05-迭代/ | Sprint 1 ✅（G3 2026-12-02）；Sprint 2 ✅（G3 2026-12-04）；Sprint 3 ✅（G3 2026-12-06）；Sprint 4 ✅（G3 2026-12-07） |
| G4 / E | 发布 v1.0 | ✅ 2026-12-07（tag `v1.0.0` + GitHub Release，不推镜像） |
| F | 变更与演进 | 🔄 CR-001 ✅；v1.1 Sprint 1、Sprint 2 G3 ✅；v1.1.0 已发布 ✅ 2026-12-22；v1.2 Sprint 1 G3 ✅、v1.2.0 已发布 ✅ 2026-12-23；v1.3 Sprint 1 G3 ✅、v1.3.0 已发布 ✅ 2026-12-24；v1.4 Sprint 1 G3 ✅、v1.4.0 已发布 ✅ 2026-12-25；v2.0 Sprint 1 G3 ✅ 2026-12-26、Sprint 2、Sprint 3 G3 ✅ 2026-12-27 |

## 下一步
1. **v2.0 Sprint 4**（版面、打印、易用，[迭代计划](docs/05-迭代/v2.0-Sprint-4.md)，Milestone `v2.0`，12 张 / 11.0 当量，起点 `d5b98f6`；**v2.0 全部 6 个 Sprint 完成前不从 `main` 发版**）：
   - Sprint 3 已完成（8 张 / 10.75 当量，另加 #606），G3 于 2026-12-27 由产品负责人通过，见 [迭代计划](docs/05-迭代/v2.0-Sprint-3.md) §8。
   - **后续 Sprint（4～6）的 G3**：子单全部合并、整体评审没有必须修的问题（按“`[必须]` 都修完并复审通过”理解）、全量 E2E 0 失败，三条都满足时由统筹者代为通过并继续；有一条不满足或要改范围就问产品负责人，发版仍由产品负责人决定（[关口记录](docs/07-工作流/关口记录.md)）。
   - **第 1 批已完成**（2026-12-27）：
     1. **#600**：✅ PR #622 已合并（`e045b8f`），只在库默认规则以 `_ci` 结尾时重查；第一版 PR #620 已关闭。
     2. **#608**（R-41 契约）：✅ PR #621 已合并（`89980e0`，2026-12-27）。
   - **降低 CI 频率**：✅ #623 / PR #624 已合并（`ab0a88c`，2026-12-27）。PR 先开草稿，评审 PASS 后 `gh pr ready` 才跑 CI；`main` 每批合完手动跑一次，规则见 `CLAUDE.md`“CI 什么时候跑”。worktree `.claude/worktrees/chore-623` 是上一会话留下的工作目录。
   - `main` 批末 CI：第 1 批合完后在 `e045b8f` 上跑过，全绿（运行号 52116602479，2026-12-27）。
   - 用 Codex 统筹时，`scripts/context_size.py` 仅读取 Claude Code 会话，无法测出本会话用量。
   - **优先级**（产品负责人 2026-12-27 定）：报表先保证功能，再考虑性能和耗时。派活和评审时写明：只在极端模板下才慢的问题，不挡功能单，另开 issue。
   - **第 2 批已完成**（2026-12-28，共 7 张，PR #632 合并为 `7518763`）：
     - Excel 写出 #609 / PR #626（`14084b7`），报表页面设置、重复表头和样式 #610 / PR #628（`2ffefeb`）。
     - 打印视图和页面设置 #611 / PR #625（`d2de02c`），选区字体、底色和边框 #612 / PR #630（`613adbd`）。[联调记录](https://github.com/taoking/ai-bi-practice/pull/625)含三种角色、撤权后的 PDF、Excel 设置和分页。Edge、桌面 Excel、跨页合并格及实物打印留给 #618 核实。
     - 图表导出 #615 / PR #629（`026a814`）、仪表盘卡片导出 #616 / PR #631（`40077e2`）及导出按钮 #617 / PR #632。卡片使用当前结果对应的筛选和联动条件重新查询，源数据变化时金额可能变化。
   - **第 3 批已完成**（2026-12-28，共 2 张，PR #634 合并为 `9c2108d`）：#613（含 #604）由 PR #633 合并（`d69bf7b`），#614 由 PR #634 实现。复制粘贴及向导共用父格变化检查，插入向导生成的内容可一步撤销。第 2 批 [主分支 CI](https://github.com/taoking/ai-bi-practice/actions/runs/52182380239) 全绿。
   - **第 4 批**（按 PR #635 合并后记录）：#618 新增 14 条、扩展 1 条，空卷全量 E2E 328 通过、0 失败、1 跳过，详见[迭代计划](docs/05-迭代/v2.0-Sprint-4.md) §10 QA 报告。第 3 批主分支 CI 52223317289 全绿。
   - **下一步**：合并后跑主分支 CI，派独立 reviewer 从 `d5b98f6` 开始整体评审，结论写到 #527，复审确认必须项均解决后核对 G3 条件。G3 时列出迭代计划 §9 的决定和 QA 未覆盖项。
   - **上游交代的事写在各 issue 的评论里，派活时要求 agent 读评论**。
   - Sprint 2 代做的 12 项决策见 [Sprint 2 计划](docs/05-迭代/v2.0-Sprint-2.md) §5.1，等产品负责人过目（Sprint 3 的 10 项已同意）。
   - 续用 reviewer 时，它的 worktree 要留到 PR 合并后再清，否则续用不了。
   - 本机演示环境的 `.env` 已加 `BI_TIME_ZONE=Asia/Shanghai`（#582 起 Compose 必填），`docker compose config -q` 通过，未启动演示环境。
   - worktree `.claude/worktrees/feat-560` 是 2026-12-26 那个会话的工作目录，PR #581 已合并，会话结束后可以移除。
   - **用户手册还没有报表一章**：Sprint 6 补分页差异、纵向合并格跨页时组名和下边线的限制（Sprint 4 §10）。发布 v2.0.0 前要补，含 `BI_TIME_ZONE`、整月范围的偏移规则，以及超过 2^53 的整数页面会舍入、很长的编号应在数据集里转成文本（#585），PostgreSQL 的 `infinity`、`NaN` 显示为空且按行 `SUM` 会跳过（《架构》§2.6.7）；以及 #600 换规则重查后，全角半角的字母、数字、括号、逗号在筛选里可能不再相等，§2.6.7 的例子同时补全（PR #622 复审）。
   - **顺带注意**：GitHub Codex 的自动评审从 PR #574 起恢复，合并前照常看一遍；`export` 的 `ExcelExporter` 构造器 `@Autowired`（PR #571 评审）、前端候选值加载逻辑重复（PR #575 评审）都是不阻塞的重构小事。
   - 不砍功能，放不下就加 Sprint（CR-008 §10.6）；Sprint 5、6 开始前补估缺的单（§10.5）；
   - `scripts/seed_demo.py`、`scripts/test_seed_demo.py` 的本地改动只留主目录，不提交、不还原。
2. 派活和合并时注意：
   - 合并前除了 CI 和评审，也看一遍 PR 上 Codex 的自动评审意见（#519 就是漏处理的）。
   - 派活时写明：清理测试环境只用 `npm run env:down`；直接执行 `docker compose … down` 会被 settings 拒绝（#498）。
3. **#449**（Jackson）：等带 3.1.10 的 Spring Boot 4.1.x。2026-12-28 为 Sprint 4 G3 核对 [Maven Central 版本表](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-dependencies/maven-metadata.xml)，4.1.x 最新稳定版仍是 [4.1.4（自带 3.1.9）](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-dependencies/4.1.4/spring-boot-dependencies-4.1.4.pom)，后续 G3 / 发布前再查。
4. 顺带小事：`QueryExecutorAlignmentTest` 的超时用例第一行加一次预热（`new FakeSources(PG, Role.EDITOR, TABLE, TABLE, TABLE).run();`），防机器很忙时偶发失败（PR #598 复审，下次改它时做）；报表随机测试：`RandomFormulas.realTotal` 注明“一份都没有时 `SUM` 为空”默认次数碰不到、要 `-Dreport.exhaustive=6` 才测得到，失败信息带上种子和模板，`requireSame` 在份数相同时会写成“has 105 copies instead of 105”，措辞要改（PR #607 评审，下次改它时做）；`ci.yml` 的 `e2e` 依赖缓存处补一句为什么没命中时不会写坏缓存（PR #506 评审，下次改 `ci.yml` 时做）；测试支持类 `DatasourcePoolCleanup` 的注释补一句，类结束时还在跑的元数据同步会被关池中断、日志有一条 `metadata.sync failed`（PR #510 评审，下次改它时做）；新建 SQL 数据集页的下拉框固定写“没有数据源”，改成和其他页一样区分搜索无结果和加载失败（PR #523 评审，只限管理员的页面，下次改它时做）；`query/sql/ast/Select.java` 无 `GROUP BY` 时 `numbered` 排除 `DenseRank`/`LongTextCount` 自身防 AST 误拼嵌套窗口函数（PR #542 评审，下次改 `query/sql/ast` 时做）。
5. 带进度的 PR 的评审发生在提交之后，评审行容易漏记，合并后按 GitHub 评审记录补到调度日志。
6. 派后端单时，按包过滤单测写 `-Dtest='org/aibi/<模块>/**/*Test,!*IT'`，原因见 `backend-dev.md`。

## 统筹者代做的决策
v1.4 期间的移到 [v1.4 Sprint 1](docs/05-迭代/v1.4-Sprint-1.md) 附录 B，2026-12-25 列给产品负责人；更早的在 [v1.3 Sprint 1](docs/05-迭代/v1.3-Sprint-1.md) 附录 A。

## 产品负责人已答复（2026-12-24）
1. “只接示例库或不敏感数据”：**不放宽**，v1.4 做完后也一样。
2. 禁止规则覆盖带 `-p`、`-f` 参数的 `docker compose … down`：**补上**，#498 / PR #499（`6feb423`）已合并。

v1.4 之后做什么：2026-12-25 产品负责人定为 v2.0 单元格级报表，见“下一步”第 1 条。

## 未决与遗留
- **#627（P2，无 Milestone）**：Excel 极端模板下不同边框和底色组合翻倍时，样式登记耗时约为原来的 3～4 倍。尚未测完整导出，不阻塞 #609。来自 PR #626 复审。
- **#411（P2，无 Milestone）**：部分并发集成测试用公共线程池，CPU 少时有失败隐患；CI 的 `backend` 没设超时。来自 PR #409。
- **#423（P2，无 Milestone）**：元数据库连接没有设 `socketTimeout`，数据库整体失联时请求可能一直占着连接。旧问题，读配置得出，未实测。来自 PR #422。
- **#430（P2，无 Milestone）**：MySQL、MariaDB 上带系列的图表可能把大小写不同的同一分组画成两类。未在页面复现。来自 PR #428。
- **#463（P2，无 Milestone）**：MariaDB 的 `TEXT` 列用 `uca1400_as_cs` 这类排序规则时，去重计数图表可能出现重复分组。开发 agent 报告，未另外复现。来自 PR #461。
- **#476（P2，无 Milestone）**：前端取消取数后，后端仍执行完旧语句并占用连接，联动连点时透视表更容易报 `QUERY_BUSY`。原有机制，v1.3.0 先由前端重试缓解（#475）。CR-007 §9 记了做之前要解决的风险。来自 Sprint 整体评审。
- **#502（P2，无 Milestone）**：查看数据源授权时会给名单里的用户加行锁，短暂挡住删除这些用户；不会死锁。改用只读批量查询要动 `user` 模块。来自 PR #501。
- **#519（P2，无 Milestone，不进 v1.4）**：数据源授权面板保存后，名单里别人的角色、停用状态可能仍显示旧的，刷新页面后正常；不影响授权判断。对照代码确认，未在页面复现。来自 PR #515 上 Codex 的自动评审，合并时漏处理。
- **#481（P2，无 Milestone）**：仪表盘上 2、3 行高的窄卡片放表格时，分页控件左侧被裁掉。旧问题。来自 PR #480。
- **#585（P2，无 Milestone）**：超过 2^53 的整数在页面上会被舍入，报表导出文件写的是原值，两边不一致。本版本不改接口。来自 Sprint 2 整体评审。
- **留意**：PR #633 的 `ReportEditorView.spec.ts` T1 全流程用例在 CI 跑 5138 ms 超出 5 秒，原提交重跑 4749 ms 通过。主分支前一次跑了 4784 ms。PR #634 再次超时并复现预览串扰，已隔离用例并将该用例超时设为 15 秒，CI 全绿。
- **#576（P2，无 Milestone）**：图表、仪表盘筛选器手填的小数超出双精度时会静默舍入。旧问题，读代码得出，未在页面复现；报表这边手填的数字已在 PR #575、#578 修，可复用它的判断函数；小数位过多的候选值仍拦不住。
- **留意**：`SecurityChainIT` 有一次 27 个用例全部报错，原因是连测试用 PostgreSQL 时 SSL 握手中断，单独重跑和完整重跑都通过，根因没查。来自 PR #596。2026-12-27 `ChartSqlIT` 又出现一次（1 个用例，重跑通过，PR #622），再出现就查。
- **留意**：`DashboardCrossFilterIT` 在评审改坏代码时有一次 6 个用例全失败，重跑同一改动又全过，原因没查明；未改动的代码连跑 7 次都通过。CI 再出现就查。来自 PR #469。
- **待核实**：#355 的开发 agent 报告，PG 的 SQL 数据集里不加引号写 `FROM sample.xxx` 会被判解析失败，加双引号正常，推测与解析器关键字有关。未查证，确认是缺陷再开 issue。
- **旧版本回退**：v1.1.0 后端能在已执行 V8 的库上启动（PR #384 实测，只测了后端 jar 加一次性 PostgreSQL，元数据库用超级用户账号，没有测 compose 和前端）。
- **暂缓评估项**：独立评审身份、管理员保护需另行配置（现在评审与开发共用一个 GitHub 账号）；其余暂缓项见本地 `审查评估-20261219.md`“需要决策或暂缓的事项”。
- **以设计文档为准**：`docs/03-设计/` 比 CR-005 正文新，两者不同时以前者为准，差异列在 PR #379 描述里。例如仪表盘查看 SQL 要传全部有值的筛选器，`ignoredFilterIds` 不触发重拉。
- **GitHub Actions 起不来**：全部工作流 `startup_failure`、0 秒时，先看运行网页上的提示。2026-12-23、2026-12-27 各遇到一次，原因都是账号邮箱要重新验证，产品负责人验证后关闭再重新打开 PR 就恢复了，不用推新提交。
- **GitHub Actions 偶有延迟**：加标签后 review-gate 运行可能晚几分钟创建，或 PR 漏触发检查；先等，再 `gh run rerun`，不要推空提交（会让评审失效）。
- **本机未跟踪文件**：仓库根有历史审查笔记 `plan.md`、`审查评估-20261219.md` 和本地会话报告 `session-report-20261208-1424.html`（均未入库），提交时请按目录精确 `git add`，避免误提交。

## 备注
- 本机演示环境：compose 项目 `aibi`，`http://localhost:18100`，配置在仓库根 `.env`（已被 `.gitignore` 忽略）。不用时 `docker compose stop`；**不要** `down -v`。
- 本机网络慢：Docker Hub、npm 偶尔超时，镜像都在本地时 E2E 用 `E2E_PULL=never`。
- 公开仓库 `taoking/ai-bi-practice`，`main` 分支保护（对管理员未生效，靠规则约束：不直推、不用 `--admin`）：必过检查 `docs` / `backend` / `frontend` / `e2e` / `review-gate` / `commit-emails`（来源锁 GitHub Actions `15368`），禁止 force push。
- 合并一律 `gh pr merge <号> --squash --delete-branch --author-email 12207705+taoking@users.noreply.github.com`，合并后确认 `MERGED` 再清 worktree 与派下游。
- 提交作者统一用 GitHub noreply 邮箱（本仓库 git config 已设置）。
