# 进度

新会话接手：在本目录启动，先读本文件和 [CLAUDE.md](CLAUDE.md)，再 `gh issue list` / `gh pr list` 看看板。

## 当前状态
- 阶段：**F 变更与演进 · v1.4.0 已发布，下一个版本 v2.0（单元格级报表），Sprint 1 G3 ✅、R-10 ✅，Sprint 2 的 11 张子单（#557～#567）全部合并 ✅，#582（相对日期改按服务器时区）✅，下一步 Sprint 整体评审和 G3**（共 6 个 Sprint）。
- **v1.4.0 于 2026-12-25 发布**（提交 `23e62dd`，tag + [GitHub Release](https://github.com/taoking/ai-bi-practice/releases/tag/v1.4.0)，不推镜像）：数据源使用授权（[CR-007](docs/06-变更/CR-007-资源级授权.md)），14 张子单、13.5 当量。#478、#524 和 Milestone `v1.4` 已关闭。内容见 [CHANGELOG](CHANGELOG.md)，过程、代做的决策和发布验证见 [v1.4 Sprint 1](docs/05-迭代/v1.4-Sprint-1.md)。
- **产品负责人 2026-12-24 授权**：四项待定都按推荐，其余由统筹者全权决定，可以新开 Sprint；收尾时列出代做的决策和还要产品负责人决定的事项，见下面。
- **演示环境**：本机 `aibi`（`http://localhost:18100`）2026-12-25 升到 v1.4.0，73 组取数结果前后一致，两个演示数据源保持“所有编辑者可用”；升级前就是停止状态，升级后也停着，在仓库根执行 `docker compose start` 启动。备份在仓库外的 `../backups/`（`aibi-20261225-pre-v1.4.0/`、`aibi-20261224-pre-v1.3.0/`、`aibi-20261223-pre-v1.2.0/`、`aibi-20261222-pre-v1.1.0/`，含 `.env`）。演示用户的密码在本机 `.env` 的 `DEMO_USER_PASSWORD`；演示数据由 `scripts/seed_demo.py` 建立，见[用户手册](docs/08-用户手册.md) §10。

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
| F | 变更与演进 | 🔄 CR-001 ✅；v1.1 Sprint 1、Sprint 2 G3 ✅；v1.1.0 已发布 ✅ 2026-12-22；v1.2 Sprint 1 G3 ✅、v1.2.0 已发布 ✅ 2026-12-23；v1.3 Sprint 1 G3 ✅、v1.3.0 已发布 ✅ 2026-12-24；v1.4 Sprint 1 G3 ✅、v1.4.0 已发布 ✅ 2026-12-25；v2.0 Sprint 1 G3 ✅ 2026-12-26 |

## 下一步
1. **v2.0 Sprint 2 收尾**（[迭代计划](docs/05-迭代/v2.0-Sprint-2.md)，Milestone `v2.0`，11 张 / 11.5 当量，起点 `0acc3f0`；**v2.0 全部 6 个 Sprint 完成前不从 `main` 发版**）：
   - **当前进度**：子单全部合并，最后一张 #564 / PR #580 `eb7c6d2`；空卷全量 E2E 296 通过 / 0 失败 / 1 跳过。各单 PR 号、提交和代做的决策见迭代计划 §5。
   - **下一步，按顺序**：
     0. **#582 ✅（PR #583）**：报表相对日期和导出取数时间按服务器时区。新增 `BI_TIME_ZONE`，Compose 部署必填；空卷全量 E2E 297 通过 / 0 失败 / 1 跳过。**拉到新 `main` 后，本机演示环境的 `.env` 要先加 `BI_TIME_ZONE=Asia/Shanghai`**，否则在仓库根执行任何 `docker compose` 命令都会报错。
     1. **Sprint 整体评审**：新派 `reviewer`，起点 `0acc3f0`，终点是 PR #583 合并后的 `main`，结论写到 #527。重点：参数候选值授权、导出审计、横向与合并格布局、前后端对契约的理解是否一致，以及各 PR 留下的事有没有人处理。
     2. `[必须]` 和涉及行为、安全、测试缺口的 `[建议]` 开 issue 修，照常单独评审；修复改了 `backend/`、`frontend/` 或部署配置的，进 G3 前重跑一次全量 E2E。修完续用同一个 reviewer 收口。
     3. 准备 **G3 材料**给产品负责人拍板，附上迭代计划 §5 的代做决策；顺带再查一次 #449（Jackson 3.1.10）。
     4. G3 通过后做 Sprint 3 的计划（Sprint 4～6 开始前补估缺的单，CR-008 §10.5）。
   - worktree `.claude/worktrees/feat-560` 是 2026-12-26 那个会话的工作目录，PR #581 已合并，会话结束后可以移除。
   - **用户手册还没有报表一章**：发布 v2.0.0 前要补，含 `BI_TIME_ZONE` 的说明。
   - **顺带注意**：GitHub Codex 的自动评审从 PR #574 起恢复，合并前照常看一遍；`export` 的 `ExcelExporter` 构造器 `@Autowired`（PR #571 评审）、前端候选值加载逻辑重复（PR #575 评审）都是不阻塞的重构小事。
   - 不砍功能，放不下就加 Sprint（CR-008 §10.6）；Sprint 4～6 开始前补估缺的单（§10.5）；
   - `scripts/seed_demo.py`、`scripts/test_seed_demo.py` 的本地改动只留主目录，不提交、不还原。
2. 派活和合并时注意：
   - 合并前除了 CI 和评审，也看一遍 PR 上 Codex 的自动评审意见（#519 就是漏处理的）。
   - 派活时写明：清理测试环境只用 `npm run env:down`；直接执行 `docker compose … down` 会被 settings 拒绝（#498）。
3. **#449**（Jackson）：等带 3.1.10 的 Spring Boot 4.1.x。2026-12-26 查过 Maven Central，4.1.x 最新仍是 4.1.4（自带 3.1.9），下个 G3 / 发布前再查。
4. 顺带小事：`BI_AUDIT_RETENTION_DAYS` 的说明写“调小后重启”，Compose 部署其实要 `docker compose up -d`（`restart` 不读新值），在 `.env.example`、《架构》§4.1、用户手册各一处（PR #583 返工时发现，下次改这几个文件时做）；`ci.yml` 的 `e2e` 依赖缓存处补一句为什么没命中时不会写坏缓存（PR #506 评审，下次改 `ci.yml` 时做）；测试支持类 `DatasourcePoolCleanup` 的注释补一句，类结束时还在跑的元数据同步会被关池中断、日志有一条 `metadata.sync failed`（PR #510 评审，下次改它时做）；新建 SQL 数据集页的下拉框固定写“没有数据源”，改成和其他页一样区分搜索无结果和加载失败（PR #523 评审，只限管理员的页面，下次改它时做）；`query/sql/ast/Select.java` 无 `GROUP BY` 时 `numbered` 排除 `DenseRank`/`LongTextCount` 自身防 AST 误拼嵌套窗口函数（PR #542 评审，下次改 `query/sql/ast` 时做）。
5. 带进度的 PR 的评审发生在提交之后，评审行容易漏记，合并后按 GitHub 评审记录补到调度日志。
6. 派后端单时，按包过滤单测写 `-Dtest='org/aibi/<模块>/**/*Test,!*IT'`，原因见 `backend-dev.md`。

## 统筹者代做的决策
v1.4 期间的移到 [v1.4 Sprint 1](docs/05-迭代/v1.4-Sprint-1.md) 附录 B，2026-12-25 列给产品负责人；更早的在 [v1.3 Sprint 1](docs/05-迭代/v1.3-Sprint-1.md) 附录 A。

## 产品负责人已答复（2026-12-24）
1. “只接示例库或不敏感数据”：**不放宽**，v1.4 做完后也一样。
2. 禁止规则覆盖带 `-p`、`-f` 参数的 `docker compose … down`：**补上**，#498 / PR #499（`6feb423`）已合并。

v1.4 之后做什么：2026-12-25 产品负责人定为 v2.0 单元格级报表，见“下一步”第 1 条。

## 未决与遗留
- **#411（P2，无 Milestone）**：部分并发集成测试用公共线程池，CPU 少时有失败隐患；CI 的 `backend` 没设超时。来自 PR #409。
- **#423（P2，无 Milestone）**：元数据库连接没有设 `socketTimeout`，数据库整体失联时请求可能一直占着连接。旧问题，读配置得出，未实测。来自 PR #422。
- **#430（P2，无 Milestone）**：MySQL、MariaDB 上带系列的图表可能把大小写不同的同一分组画成两类。未在页面复现。来自 PR #428。
- **#463（P2，无 Milestone）**：MariaDB 的 `TEXT` 列用 `uca1400_as_cs` 这类排序规则时，去重计数图表可能出现重复分组。开发 agent 报告，未另外复现。来自 PR #461。
- **#476（P2，无 Milestone）**：前端取消取数后，后端仍执行完旧语句并占用连接，联动连点时透视表更容易报 `QUERY_BUSY`。原有机制，v1.3.0 先由前端重试缓解（#475）。CR-007 §9 记了做之前要解决的风险。来自 Sprint 整体评审。
- **#502（P2，无 Milestone）**：查看数据源授权时会给名单里的用户加行锁，短暂挡住删除这些用户；不会死锁。改用只读批量查询要动 `user` 模块。来自 PR #501。
- **#519（P2，无 Milestone，不进 v1.4）**：数据源授权面板保存后，名单里别人的角色、停用状态可能仍显示旧的，刷新页面后正常；不影响授权判断。对照代码确认，未在页面复现。来自 PR #515 上 Codex 的自动评审，合并时漏处理。
- **#481（P2，无 Milestone）**：仪表盘上 2、3 行高的窄卡片放表格时，分页控件左侧被裁掉。旧问题。来自 PR #480。
- **#576（P2，无 Milestone）**：图表、仪表盘筛选器手填的小数超出双精度时会静默舍入。旧问题，读代码得出，未在页面复现；报表这边手填的数字已在 PR #575、#578 修，可复用它的判断函数；小数位过多的候选值仍拦不住。
- **留意**：`DashboardCrossFilterIT` 在评审改坏代码时有一次 6 个用例全失败，重跑同一改动又全过，原因没查明；未改动的代码连跑 7 次都通过。CI 再出现就查。来自 PR #469。
- **待核实**：#355 的开发 agent 报告，PG 的 SQL 数据集里不加引号写 `FROM sample.xxx` 会被判解析失败，加双引号正常，推测与解析器关键字有关。未查证，确认是缺陷再开 issue。
- **旧版本回退**：v1.1.0 后端能在已执行 V8 的库上启动（PR #384 实测，只测了后端 jar 加一次性 PostgreSQL，元数据库用超级用户账号，没有测 compose 和前端）。
- **暂缓评估项**：独立评审身份、管理员保护需另行配置（现在评审与开发共用一个 GitHub 账号）；其余暂缓项见本地 `审查评估-20261219.md`“需要决策或暂缓的事项”。
- **以设计文档为准**：`docs/03-设计/` 比 CR-005 正文新，两者不同时以前者为准，差异列在 PR #379 描述里。例如仪表盘查看 SQL 要传全部有值的筛选器，`ignoredFilterIds` 不触发重拉。
- **GitHub Actions 起不来**：全部工作流 `startup_failure`、0 秒时，先看运行网页上的提示。2026-12-23 遇到过一次，原因是账号邮箱要重新验证，产品负责人验证后关闭再重新打开 PR 就恢复了，不用推新提交。
- **GitHub Actions 偶有延迟**：加标签后 review-gate 运行可能晚几分钟创建，或 PR 漏触发检查；先等，再 `gh run rerun`，不要推空提交（会让评审失效）。
- **本机未跟踪文件**：仓库根有历史审查笔记 `plan.md`、`审查评估-20261219.md` 和本地会话报告 `session-report-20261208-1424.html`（均未入库），提交时请按目录精确 `git add`，避免误提交。

## 备注
- 本机演示环境：compose 项目 `aibi`，`http://localhost:18100`，配置在仓库根 `.env`（已被 `.gitignore` 忽略）。不用时 `docker compose stop`；**不要** `down -v`。
- 本机网络慢：Docker Hub、npm 偶尔超时，镜像都在本地时 E2E 用 `E2E_PULL=never`。
- 公开仓库 `taoking/ai-bi-practice`，`main` 分支保护（对管理员未生效，靠规则约束：不直推、不用 `--admin`）：必过检查 `docs` / `backend` / `frontend` / `e2e` / `review-gate` / `commit-emails`（来源锁 GitHub Actions `15368`），禁止 force push。
- 合并一律 `gh pr merge <号> --squash --delete-branch --author-email 12207705+taoking@users.noreply.github.com`，合并后确认 `MERGED` 再清 worktree 与派下游。
- 提交作者统一用 GitHub noreply 邮箱（本仓库 git config 已设置）。
