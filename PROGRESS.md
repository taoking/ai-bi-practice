# 进度

新会话接手：在本目录启动，先读本文件和 [CLAUDE.md](CLAUDE.md)，再 `gh issue list` / `gh pr list` 看看板。

## 当前状态
- 阶段：**D Sprint 1 收尾中**：骨架、账号、数据源连接。计划见 [docs/05-迭代/Sprint-1.md](docs/05-迭代/Sprint-1.md)
- 已合入：后端 #27/#41 骨架、#29 登录、#31 用户管理、#33 连接与只读检查、#60；前端 #28/#42/#30/#32/#35/#76 全部；基建 #23 #24 #25 #26 #49 #51 #66 #37（部分）；文档 #22 #40 #47（ADR-007）#48 #73
- 进行中：#34 数据源增删改查（backend-dev，Sprint 1 最后一个开发 issue）；#36 E2E（qa，数据源用例等 #34）
- 剩余：#68 最后一条（删固定数据分支，等 #34）；#37 余项（Ajv 样例校验、契约差异、E2E job、docs job 固定运行时、CLAUDE.md 前端命令补 check:dist）；#45 余项；#64 第二批回写（architect）；#19（Sprint 3 前）；P2：#8、#9
- 设计以 main 上 `docs/03-设计/`、`docs/04-决策/` 为准（ADR-001～007）

## 阶段进度
| 阶段 | 内容 | 状态 |
|---|---|---|
| A 立项 | 章程、CLAUDE.md、5 个 agent 定义、settings、PR/issue 模板、CI 骨架、GitHub 仓库、标签 | ✅ 2026-11-30（CI 绿；三个 issue 模板已被识别；仓库公开 + 分支保护 + review-gate） |
| B 方案探索 | 全量功能清单、方案选项对比、取舍与版本方案 + 评审意见 | ✅ 2026-11-30（PR #7，评审三轮：必须 3 → 2 → 0） |
| G1 | 取舍定版本 | ✅ 2026-11-30（10 题全选推荐：标准版 + 砍线，上限 6 个 Sprint） |
| C 设计 | PRD、架构、数据模型、openapi.yaml、ADR | ✅ 2026-11-30（PR #13 评审 4 轮；PR #18 评审 2 轮） |
| G2 | 设计评审 | ✅ 2026-11-30（通过，遗留 #19） |
| D Sprint | 见 docs/05-迭代/ | 🔄 Sprint 1 进行中 |
| G4 / E | 发布 v1.0 | ⬜ |
| F | 变更与演进 | ⬜ |

## 下一步
1. #34 合入后：通知 qa 补齐 #36 的数据源用例和 V2 复验；派 frontend-dev 做 #68 最后一条。
2. 统筹者：#37 余项（契约差异检查在 #34 合入后做；E2E job 在 #36 合入后加，Sprint 1、2 不设必过）；#45 余项。
3. architect：#64 第二批回写（ADR-006 SET ROLE 规则、ADR-007 状态等，条目都在 issue 里）。
4. 全部合入后发起 **G3**：演示 + QA 报告 + 两端分别报告完成当量（Sprint-1.md §5）。

## 待办
- ✅ 越权测试已进 PRD §2.3 和章程 §6 DoD（#14）。
- ✅ 契约扩展字段确为 `x-roles` / `x-owner-check`，与 reviewer.md 一致。
- #15 Maven Wrapper：并入 #23。

## 备注
- **review-gate 合并注意**：每个事件类型是独立的检查套件，只要有一个红色运行残留，分支保护就会拒绝合并。#55 合入后不再监听评审事件。在那之前开的 PR 如果还没合并 main，可能残留评审事件触发的红色运行，合并前用 `gh pr checks <号>` 确认，必要时 `gh run rerun <id>`。**合并后要确认 PR 状态是 MERGED，再清理 worktree、派下游任务**。
- 本机网络慢：Docker Hub、npm 偶尔超时，Testcontainers 首次拉镜像可能超过 2 分钟；镜像都在本地时用 `--pull never`。
- 已改用公开仓库 `taoking/ai-bi-practice`，`main` 开了分支保护（含管理员）：必过检查 docs / backend / frontend / review-gate，禁止 force push。
- 同一账号不能 approve 自己的 PR，评审结论看 PR 评论里的 `VERDICT:` 行和 `review:pass` 标签；`review-gate` 检查把它变成了硬关卡。
- 立项阶段已用 PR #1 端到端验证：review-gate 拦截未评审合并 → 评审 PASS 后放行 → 新提交自动撤销 → 复审 → 合并。
- 本会话 agent 上下文经验：同一 PR 多轮修订续用同一 agent；新一批工作新开 agent（单个 agent 到 30 万 token 左右就该换）。
- 旧私有仓库已删除（#2 已关）。合并一律 `--author-email <noreply>`，见 CLAUDE.md。
- 提交作者统一用 GitHub noreply 邮箱（本仓库 git config 已设置）。
- `/agents` 向导已被 Claude Code 移除；验证项目 agent 是否加载：在本目录新会话里问"列出你可用的 subagent 类型"。

