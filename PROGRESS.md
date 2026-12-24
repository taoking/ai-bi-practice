# 进度

新会话接手：在本目录启动，先读本文件和 [CLAUDE.md](CLAUDE.md)，再 `gh issue list` / `gh pr list` 看看板。

## 当前状态
- 阶段：**F 变更与演进 · v1.4 Sprint 1 进行中**。资源级授权，[CR-007](docs/06-变更/CR-007-资源级授权.md)（#478），13.5 当量、14 张子单，Milestone `v1.4`，由统筹者代产品负责人在关口决定。计划见 [v1.4 Sprint 1](docs/05-迭代/v1.4-Sprint-1.md)，已合并子单 8 / 14，8.5 / 13.5 当量。
- **v1.3.0 于 2026-12-24 发布**（提交 `3d68711`，tag + [GitHub Release](https://github.com/taoking/ai-bi-practice/releases/tag/v1.3.0)，不推镜像）：图表联动、透视表。#427、#482 和 Milestone `v1.3` 已关闭。内容见 [CHANGELOG](CHANGELOG.md)，过程、代做的决策和发布验证见 [v1.3 Sprint 1](docs/05-迭代/v1.3-Sprint-1.md)。
- **产品负责人 2026-12-24 授权**：四项待定都按推荐，其余由统筹者全权决定，可以新开 Sprint；收尾时列出代做的决策和还要产品负责人决定的事项，见下面两节。
- **演示环境**：本机 `aibi`（`http://localhost:18100`）2026-12-24 升到 v1.3.0，73 组取数结果前后一致；升级前就是停止状态，升级后也停着，在仓库根执行 `docker compose start` 启动。备份在仓库外的 `../backups/`（`aibi-20261224-pre-v1.3.0/`、`aibi-20261223-pre-v1.2.0/`、`aibi-20261222-pre-v1.1.0/`，含 `.env`）。演示用户的密码在本机 `.env` 的 `DEMO_USER_PASSWORD`；演示数据由 `scripts/seed_demo.py` 建立，见[用户手册](docs/08-用户手册.md) §10。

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
| F | 变更与演进 | 🔄 CR-001 ✅；v1.1 Sprint 1、Sprint 2 G3 ✅；v1.1.0 已发布 ✅ 2026-12-22；v1.2 Sprint 1 G3 ✅、v1.2.0 已发布 ✅ 2026-12-23；v1.3 Sprint 1 G3 ✅、v1.3.0 已发布 ✅ 2026-12-24；CR-007 ✅ 已接受，v1.4 Sprint 1 🔄 |

## 下一步
1. **v1.4 第 1～3 批 ✅**，各单的 PR 和提交号见 [v1.4 Sprint 1](docs/05-迭代/v1.4-Sprint-1.md) §6。后端各出口的授权已齐，占位的 400 全部去掉；界面还没有授权面板，只能调接口收紧。
2. **第 4 批进行中**：#490（前端授权面板，分支 `feat/490-datasource-access-panel`，frontend-dev）和 #458（`query`，分支 `fix/458-result-column-nulls`，backend-dev）并行；接着分别是 #491、#470。#490 的合并条件（#486～#489 合并、旧 `validateSpec` 删掉）已满足。之后的批次、依赖和安全约束见 [v1.4 Sprint 1](docs/05-迭代/v1.4-Sprint-1.md) §3，各单的验收标准已按 PR #495 评审改准。**全部合并前不从 `main` 发版**，补丁版从 tag `v1.3.0` 拉分支。
   - 派活时写明：清理测试环境只用 `npm run env:down`；直接执行 `docker compose … down` 会被 settings 拒绝（#498）。
3. **#449**（Jackson）：等带 3.1.10 的 Spring Boot 4.1.x。2026-12-24 查过，4.1.x 最新仍是 4.1.4（自带 3.1.9），已写进 v1.3.0 的已知限制。v1.4.0 发布前再查。
4. 顺带小事：`recordBestEffort` 的 Javadoc 补 3 秒上限（`common/audit/AuditRecorder.java`，下次改 `common` 时做）；`ci.yml` 的 `e2e` 依赖缓存处补一句为什么没命中时不会写坏缓存（PR #506 评审，下次改 `ci.yml` 时做）；测试支持类 `DatasourcePoolCleanup` 的注释补一句，类结束时还在跑的元数据同步会被关池中断、日志有一条 `metadata.sync failed`（PR #510 评审，下次改它时做）。
5. 带进度的 PR 的评审发生在提交之后，评审行容易漏记，合并后按 GitHub 评审记录补到调度日志。
6. 派后端单时，按包过滤单测写 `-Dtest='org/aibi/<模块>/**/*Test,!*IT'`，原因见 `backend-dev.md`。

## 统筹者代做的决策（待向产品负责人报告）
2026-12-24 起，依据当天的授权。以前会话的已在交接时列出，移到 [v1.3 Sprint 1](docs/05-迭代/v1.3-Sprint-1.md) 附录 A。
- 下个版本的主题定为**资源级授权**，按 CR-007 的 1A～8A、9B、10A 接受（版本号 v1.4.0），见[关口记录](docs/07-工作流/关口记录.md)。
- #476（后端取消旧语句）不进 v1.4：关页面、断网时不会取消，晚到的取消可能误杀别人的语句，方案没成熟。
- #472 允许 frontend-dev 在 `e2e/` 加一条布局用例（单测量不了真实尺寸），是角色分工的一次例外。
- #472 的布局：窗口窄于 1440px 时配置区移到预览下方，「保存」要向下滚动：接受。
- 数据源持续繁忙时，仪表盘图表最晚约 20 秒才显示错误（自动重试 2 次）：接受。
- 仪表盘矮而窄的表格卡片分页被裁是旧问题：另开 #481（P2），不进 v1.3.0，写进已知限制。
- v1.4 的契约在 v1.3.0 发布完成前就开始起草，打 tag 之后才合并，为了省时间。
- 越权检查加上数据源授权：章程 §6 第 4 条和 `reviewer.md` 都提到 `x-datasource-access`（PR #495 评审提出）。
- `e2e` 直接用 `backend` job 缓存的 Maven 依赖（#505，PR #506，`1495dbf`），不占 Sprint 当量，不影响必过条件。
- 第 3 批合并后按计划判断砍线：实际用掉 8.5 当量，等于计划，**不砍**，#458、#470 和“已经公开的内容”页面都保留。
- #508（测试连接数接近上限）提到 P1 并在本批做掉，不占 Sprint 当量。
- 管理员按数据源筛选仪表盘时要展开布局 JSON、没有索引，“已停用的联动”个数在并发修改时可能对不上：接受，没测过大数据量（PR #512）。
- 查看授权时给用户加行锁：接受，另开 #502（P2），不进 v1.4。
- `e2e` 复用 `backend` job 缓存的 Maven 发行包（#465，PR #496），`ci.yml` 改了 `e2e` job，不影响必过条件。

## 产品负责人已答复（2026-12-24）
1. “只接示例库或不敏感数据”：**不放宽**，v1.4 做完后也一样。
2. 禁止规则覆盖带 `-p`、`-f` 参数的 `docker compose … down`：**补上**，#498 / PR #499（`6feb423`）已合并。

目前没有待产品负责人决定的事项。

## 未决与遗留
- **#411（P2，无 Milestone）**：部分并发集成测试用公共线程池，CPU 少时有失败隐患；CI 的 `backend` 没设超时。来自 PR #409。
- **#423（P2，无 Milestone）**：元数据库连接没有设 `socketTimeout`，数据库整体失联时请求可能一直占着连接。旧问题，读配置得出，未实测。来自 PR #422。
- **#430（P2，无 Milestone）**：MySQL、MariaDB 上带系列的图表可能把大小写不同的同一分组画成两类。未在页面复现。来自 PR #428。
- **#458（P2，并入 v1.4）**：`ResultColumn` 的 `timeGrain`、`aggregation` 没有值时返回 null，契约只允许省略。来自 PR #456。
- **#463（P2，无 Milestone）**：MariaDB 的 `TEXT` 列用 `uca1400_as_cs` 这类排序规则时，去重计数图表可能出现重复分组。开发 agent 报告，未另外复现。来自 PR #461。
- **#470（P2，并入 v1.4）**：筛选值或联动值含 NUL 字符时 PostgreSQL 返回 502，应为 400。旧问题，只有直接调接口才会遇到。来自 PR #469。
- **#476（P2，无 Milestone）**：前端取消取数后，后端仍执行完旧语句并占用连接，联动连点时透视表更容易报 `QUERY_BUSY`。原有机制，v1.3.0 先由前端重试缓解（#475）。CR-007 §9 记了做之前要解决的风险。来自 Sprint 整体评审。
- **#502（P2，无 Milestone）**：查看数据源授权时会给名单里的用户加行锁，短暂挡住删除这些用户；不会死锁。改用只读批量查询要动 `user` 模块。来自 PR #501。
- **#481（P2，无 Milestone）**：仪表盘上 2、3 行高的窄卡片放表格时，分页控件左侧被裁掉。旧问题。来自 PR #480。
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
