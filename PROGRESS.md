# 进度

新会话接手：在本目录启动，先读本文件和 [CLAUDE.md](CLAUDE.md)，再 `gh issue list` / `gh pr list` 看看板。

## 当前状态
- 阶段：**D Sprint 2 进行中（2026-12-03 开工）**：查询链路（PG + MySQL）+ 表格 / 柱 / 折线 / 指标卡渲染。计划见 [docs/05-迭代/Sprint-2.md](docs/05-迭代/Sprint-2.md)
- 计划当量：后端 10.25（#92～#97）、前端 8.25（#98～#102）；QA #103；回写 #104（各 PR 的回写点都记在它的评论里）
- 已合并（截至 2026-12-04）：计划 #91；后端 #92～#97（后端计划全部完成）；前端 #98～#102（前端计划全部完成）；QA #103 前三条（PR #122）；统筹者 #37（PR #108、#125，已关）、#45 探针（PR #109）；计划外 #107、#115、#118
- **Sprint 2 计划内开发 issue 全部合入（2026-12-04）**；PR #128 评审确认 G3 后端验收满足
- 进行中：QA #103 G3 报告；architect #104 设计回写
- G3 前还要做：等 #103、#104 合入；统筹者补 Sprint-2.md §6（实际），准备 G3 关口材料（含砍线决策：累计 R）
- 统筹者待办：#45 第二部分（探针运行全部 `startup_failure`，原因只在登录后的网页显示，待产品负责人看，见 #45 评论）；#126 收尾小项
- 未关的小项：#85、#89（后端 P2，已累积多条评审建议）、#126（P2）、#19（Sprint 3 前，architect）、#8、#9
- `contract` 检查（非必过）在 main 上为绿

## 阶段进度
| 阶段 | 内容 | 状态 |
|---|---|---|
| A 立项 | 章程、CLAUDE.md、5 个 agent 定义、settings、PR/issue 模板、CI 骨架、GitHub 仓库、标签 | ✅ 2026-11-30（CI 绿；三个 issue 模板已被识别；仓库公开 + 分支保护 + review-gate） |
| B 方案探索 | 全量功能清单、方案选项对比、取舍与版本方案 + 评审意见 | ✅ 2026-11-30（PR #7，评审三轮：必须 3 → 2 → 0） |
| G1 | 取舍定版本 | ✅ 2026-11-30（10 题全选推荐：标准版 + 砍线，上限 6 个 Sprint） |
| C 设计 | PRD、架构、数据模型、openapi.yaml、ADR | ✅ 2026-11-30（PR #13 评审 4 轮；PR #18 评审 2 轮） |
| G2 | 设计评审 | ✅ 2026-11-30（通过，遗留 #19） |
| D Sprint | 见 docs/05-迭代/ | Sprint 1 ✅（G3 2026-12-02）；Sprint 2 🔄（2026-12-03 开工） |
| G4 / E | 发布 v1.0 | ⬜ |
| F | 变更与演进 | ⬜ |

## 下一步（2026-12-04 交接：上一会话记录超过 5 MB，换新会话）
1. **等两个 PR**（上一会话派出的 agent 仍在跑，交回时会建 PR；新会话用 `gh pr list` 看）：
   - QA #103 余项，分支 `test/103-g3-report`：G3 QA 报告写进 Sprint-2.md §7，含后端 verify、`dev:fixtures` 样例页 4 个 `ready` 实测、E2E 全量、隔离复验、`paid_at` 区间建议。
   - architect #104，分支 `docs/104-sprint2-writeback`：按 #104 评论逐条回写设计文档，架构.md 末尾加回写记录。
   - 若一段时间后仍不见 PR、远端也没有分支，按 issue 正文重新派（任务说明照 CLAUDE.md 模板）。
2. 两个 PR 各派新 reviewer 审，通过后合并（同时只 1 个评审）。
3. 统筹者写 Sprint-2.md §6（实际）：计划 18.5（后 10.25 / 前 8.25）全部合入；R 待 QA 验收后算，累计分母 37.25；计划外工作（#107、#115、#118、#126 及统筹者 #37、#45 探针）；评审统计（调度日志里有每单的必须 / 建议 / 疑问）。
4. 准备 G3 关口材料，用 AskUserQuestion 让产品负责人拍板：是否通过、砍线（按累计 R 和《取舍与版本方案》§3.2；R ≥ 0.8 不砍）、容量参数、带入 Sprint 3 的项。
5. G3 后写 §8 复盘，开 Sprint 3 计划。Sprint 3 开工时把 CI 的 `CONTRACT_SPRINT` 改成 3。

## 未决与遗留
- **#45**：`gate-probe.yml`（`pull_request_target`）每次运行都是 `startup_failure`，原因只在登录后的网页显示（run 47090520432）。等产品负责人看后再决定 review-gate 怎么改；探针工作流还在 main 上，第二个 PR 里删。PR #109 评审提醒：PR 可以新建同名 `review-gate` 检查绕过关卡，要一并处理。
- **#89**（后端 P2）已累积多条评审建议：MariaDB `@@version_comment`、MySQL 错误原文带客户端 IP、cause 链工具方法、PG NaN/Infinity 与超范围年份、PG DATE 截断在 Pacific/Apia 偏移、负偏移时区用例。#85、#126（P2）也未做。
- GitHub 偶有延迟：加标签后 review-gate 运行晚几分钟才创建（期间显示红），或 PR 一个检查都不触发（关闭再重开）。先等，再 `gh run rerun`，不要推空提交（会让评审失效）。
- 用量上限经常打断 agent：续做前先看 worktree 有没有未提交的改动；worktree 被清掉且分支没有提交时直接重派。

## 待办
- ✅ 越权测试已进 PRD §2.3 和章程 §6 DoD（#14）。
- ✅ 契约扩展字段确为 `x-roles` / `x-owner-check`，与 reviewer.md 一致。
- #15 Maven Wrapper：已随 #23 完成。

## 备注
- 本机开着一套演示环境（compose 项目 `aibi`，`http://localhost:18100`，配置在仓库根 `.env`，已被 .gitignore 忽略）。不用时 `docker compose stop`；**不要** `down -v`。
- **review-gate 合并注意**：每个事件类型是独立的检查套件，只要有一个红色运行残留，分支保护就会拒绝合并。#55 合入后不再监听评审事件。在那之前开的 PR 如果还没合并 main，可能残留评审事件触发的红色运行，合并前用 `gh pr checks <号>` 确认，必要时 `gh run rerun <id>`。**合并后要确认 PR 状态是 MERGED，再清理 worktree、派下游任务**。
- 本机网络慢：Docker Hub、npm 偶尔超时，Testcontainers 首次拉镜像可能超过 2 分钟；镜像都在本地时用 `--pull never`。
- 已改用公开仓库 `taoking/ai-bi-practice`，`main` 开了分支保护（含管理员）：必过检查 docs / backend / frontend / review-gate，禁止 force push。
- 同一账号不能 approve 自己的 PR，评审结论看 PR 评论里的 `VERDICT:` 行和 `review:pass` 标签；`review-gate` 检查把它变成了硬关卡。
- 立项阶段已用 PR #1 端到端验证：review-gate 拦截未评审合并 → 评审 PASS 后放行 → 新提交自动撤销 → 复审 → 合并。
- 本会话 agent 上下文经验：同一 PR 多轮修订续用同一 agent；新一批工作新开 agent（单个 agent 到 30 万 token 左右就该换）。
- 旧私有仓库已删除（#2 已关）。合并一律 `--author-email <noreply>`，见 CLAUDE.md。
- 提交作者统一用 GitHub noreply 邮箱（本仓库 git config 已设置）。
- `/agents` 向导已被 Claude Code 移除；验证项目 agent 是否加载：在本目录新会话里问"列出你可用的 subagent 类型"。

