# 进度

新会话接手：在本目录启动，先读本文件和 [CLAUDE.md](CLAUDE.md)，再 `gh issue list` / `gh pr list` 看看板。

## 当前状态
- 阶段：**F 变更与演进 · v1.2.0 已发布，下个版本主题为图表功能**（产品负责人 2026-12-23 定，版本号未定）。变更单 CR-006（#427）在 PR #428，等第 3 轮复审。
- **v1.2.0 于 2026-12-23 发布**（提交 `cdf229e`，tag + [GitHub Release](https://github.com/taoking/ai-bi-practice/releases/tag/v1.2.0)，不推镜像）：审计日志、查看 SQL（CR-005 #352）和 SQL 数据集报错脱敏（#355）。#352 和 Milestone `v1.2` 已关闭。内容见 [CHANGELOG](CHANGELOG.md)，过程、整体评审和发布验证见 [v1.2 Sprint 1](docs/05-迭代/v1.2-Sprint-1.md) §6 和附录，G3、G4 决定见[关口记录](docs/07-工作流/关口记录.md)。
- **规则刚调整**（2026-12-22～23，#395、#401、#418、#431）：会话只看上下文，每合完一个 PR 或做完一个批次查一次，不到 32 万 token 就继续下一批，达到就不再派新子进程，做完预计 5 万以内的活后收尾，总量尽量不超过 37 万；涉及行为、安全、测试缺口的 `[建议]` 当场修；文档类 PR 送审前自查；G3 前加 Sprint 整体评审。细则见 [CLAUDE.md](CLAUDE.md)，决定见[关口记录](docs/07-工作流/关口记录.md)。
- **演示环境**：本机 `aibi`（`http://localhost:18100`）2026-12-23 升到 v1.2.0，45 组图表结果和 12 张业务表前后一致。升级前的元数据库和 `.env`（含 `BI_ENCRYPTION_KEY`）备份在仓库外的 `../backups/aibi-20261223-pre-v1.2.0/`，已验证可恢复；v1.1.0 升级前的备份 `aibi-20261222-pre-v1.1.0/` 也还在。演示用户的密码在本机 `.env` 的 `DEMO_USER_PASSWORD`；演示数据由 `scripts/seed_demo.py` 建立，见[用户手册](docs/08-用户手册.md) §10。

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
| F | 变更与演进 | 🔄 CR-001 ✅；v1.1 Sprint 1、Sprint 2 G3 ✅；v1.1.0 已发布 ✅ 2026-12-22；v1.2 Sprint 1 G3 ✅、v1.2.0 已发布 ✅ 2026-12-23 |

## 下一步
1. **PR #428（CR-006，#427）第 3 轮复审**：分支 `docs/427-cr-006-chart-features`，worktree `.claude/worktrees/agent-a25e548d0ade65881`，已推送到 `70cc0c2`。前两轮都打回，意见已全部改完。按规则新派 reviewer，只看增量 `b78738e..70cc0c2`，核对第 2 轮的 2 条 `[必须]` 和 3 条 `[建议]`。通过且 CI 全绿后合并，清理 worktree。
   - 然后上 **CR 关口**，问产品负责人变更单 §8 的 6 题：做哪几项（推荐方案甲：联动标准 + 透视表标准 + #380、#386、#413、#416，14.5 当量，余量只有 0.5）、查看者能否点击联动、并入哪些 P2、版本号（推荐 v1.3.0）、上传数据存哪（仅选乙、丙时）、透视表性能不达标怎么办。接受前不开发。
   - 统筹者已定：契约检查不允许红着合并，后端占位并进契约 PR。
2. **#429（P1）**：后端自带的 Tomcat 11.0.27 在多条官方安全修复的影响范围内，是否真受影响没有逐条核对。派 backend-dev 核对并升级 Spring Boot 4.1.x；确认受影响时请产品负责人定要不要发 v1.2.1。还没派。
3. **本进度分支** `docs/v1.3-planning-progress`（worktree `.claude/worktrees/session-stop-rule`，已推送，还没开 PR）：接着在上面更新，和关口决定一起开文档 PR 送审。
4. CR-006 接受后写迭代计划、拆子单，契约先行。
5. 顺带小事：`recordBestEffort` 的 Javadoc 补 3 秒上限（PR #422 评审建议，后移）。它在 `backend/src/main/java/org/aibi/common/audit/AuditRecorder.java`，下次改 `common` 模块时做。
6. 带进度的 PR 的评审发生在提交之后，评审行容易漏记，合并后按 GitHub 评审记录补到调度日志。
7. 派后端单时，按包过滤单测写 `-Dtest='org/aibi/<模块>/**/*Test,!*IT'`，原因见 `backend-dev.md`。

## 未决与遗留
- **#380（P2，无 Milestone）**：产品负责人 2026-12-22 定，**收紧，放下个版本**。已实测 `SQL_PARSE_ERROR` 向 EDITOR、VIEWER 返回行列号，补充的验收标准在 issue 评论里。
- **#386（P2，无 Milestone）**：SQL 数据集预览失败时，页面误提示“来源表可能已被删除或修改”。读代码得出，未在页面上实测。
- **#416（P2，无 Milestone）**：字段候选值加载失败时页面不显示错误码和请求 ID，配置筛选器默认值处没有任何提示。读代码得出，未在页面上复现。
- **#411（P2，无 Milestone）**：部分并发集成测试用公共线程池，CPU 少时有失败隐患；CI 的 `backend` 没设超时。来自 PR #409。
- **#423（P2，无 Milestone）**：元数据库连接没有设 `socketTimeout`，数据库整体失联时请求可能一直占着连接。旧问题，读配置得出，未实测。来自 PR #422。
- **#430（P2，无 Milestone）**：MySQL、MariaDB 上带系列的图表可能把大小写不同的同一分组画成两类。未在页面复现。来自 PR #428。
- **待核实**：#355 的开发 agent 报告，PG 的 SQL 数据集里不加引号写 `FROM sample.xxx` 会被判解析失败，加双引号正常，推测与解析器关键字有关。未查证，确认是缺陷再开 issue。
- **旧版本回退**：v1.1.0 后端能在已执行 V8 的库上启动（PR #384 实测，只测了后端 jar 加一次性 PostgreSQL，元数据库用超级用户账号，没有测 compose 和前端）。
- **暂缓评估项**：独立评审身份、管理员保护需另行配置（现在评审与开发共用一个 GitHub 账号）；其余暂缓项见本地 `审查评估-20261219.md`“需要决策或暂缓的事项”。
- **以设计文档为准**：`docs/03-设计/` 比 CR-005 正文新，两者不同时以前者为准，差异列在 PR #379 描述里。例如仪表盘查看 SQL 要传全部有值的筛选器，`ignoredFilterIds` 不触发重拉。
- **CI 的 `e2e` 偶尔因下载 Maven 失败**：2026-12-22 PR #406、#408 各一次，构建后端镜像时取不到 Maven 发行包，用例没有开始跑；`gh run rerun <run> --failed` 后都通过。当天共至少 4 次，已开 #413（P2，无 Milestone）。
- **GitHub Actions 偶有延迟**：加标签后 review-gate 运行可能晚几分钟创建，或 PR 漏触发检查；先等，再 `gh run rerun`，不要推空提交（会让评审失效）。
- **本机未跟踪文件**：仓库根有历史审查笔记 `plan.md`、`审查评估-20261219.md` 和本地会话报告 `session-report-20261208-1424.html`（均未入库），提交时请按目录精确 `git add`，避免误提交。

## 备注
- 本机演示环境：compose 项目 `aibi`，`http://localhost:18100`，配置在仓库根 `.env`（已被 `.gitignore` 忽略）。不用时 `docker compose stop`；**不要** `down -v`。
- 本机网络慢：Docker Hub、npm 偶尔超时，镜像都在本地时 E2E 用 `E2E_PULL=never`。
- 公开仓库 `taoking/ai-bi-practice`，`main` 分支保护（对管理员未生效，靠规则约束：不直推、不用 `--admin`）：必过检查 `docs` / `backend` / `frontend` / `e2e` / `review-gate` / `commit-emails`（来源锁 GitHub Actions `15368`），禁止 force push。
- 合并一律 `gh pr merge <号> --squash --delete-branch --author-email 12207705+taoking@users.noreply.github.com`，合并后确认 `MERGED` 再清 worktree 与派下游。
- 提交作者统一用 GitHub noreply 邮箱（本仓库 git config 已设置）。
