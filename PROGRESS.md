# 进度

新会话接手：在本目录启动，先读本文件和 [CLAUDE.md](CLAUDE.md)，再 `gh issue list` / `gh pr list` 看看板。

## 当前状态
- 阶段：**G2 ✅ 已通过**（2026-11-30）→ 下一步 **D Sprint 1：骨架、账号、数据源连接**
- 设计以 main 上 `docs/03-设计/`（PRD、架构、数据模型、openapi.yaml）和 `docs/04-决策/`（ADR-001～006）为准；版本范围见 [docs/02-规划/版本规划.md](docs/02-规划/版本规划.md)；Milestone `v1.0`
- 未关 issue：#19 明细排序跳过 UNKNOWN 列（P1，Sprint 3 前，architect）；#15 Maven Wrapper（P1，Sprint 1 骨架时，统筹者）；#8 CI 邮箱检查、#9 check_links 外链提示（P2）

## 阶段进度
| 阶段 | 内容 | 状态 |
|---|---|---|
| A 立项 | 章程、CLAUDE.md、5 个 agent 定义、settings、PR/issue 模板、CI 骨架、GitHub 仓库、标签 | ✅ 2026-11-30（CI 绿；三个 issue 模板已被识别；仓库公开 + 分支保护 + review-gate） |
| B 方案探索 | 全量功能清单、方案选项对比、取舍与版本方案 + 评审意见 | ✅ 2026-11-30（PR #7，评审三轮：必须 3 → 2 → 0） |
| G1 | 取舍定版本 | ✅ 2026-11-30（10 题全选推荐：标准版 + 砍线，上限 6 个 Sprint） |
| C 设计 | PRD、架构、数据模型、openapi.yaml、ADR | ✅ 2026-11-30（PR #13 评审 4 轮；PR #18 评审 2 轮） |
| G2 | 设计评审 | ✅ 2026-11-30（通过，遗留 #19） |
| D Sprint | 见 docs/05-迭代/ | ⬜ |
| G4 / E | 发布 v1.0 | ⬜ |
| F | 变更与演进 | ⬜ |

## 下一步：Sprint 1 怎么做（新会话）
1. 统筹者按《取舍与版本方案》§4.1 Sprint 1 行和 PRD 里标 Sprint 1 的用户故事拆 issue（每个带验收标准、`size`、`area`，挂 `v1.0`；`size:L` 先拆）；写 `docs/05-迭代/Sprint-1.md`（计划当量：后端约 11、前端约 9，容量 10/agent，后端超量要先说明从哪腾出）。
2. 统筹者先做脚手架：`backend/`、`frontend/` 最小骨架让 CI 跑通，#15 Maven Wrapper，compose（含示例库 PG + MySQL 独立实例）。骨架合入后再派开发 agent。
3. 共享文件归属按《架构》§5.4：`openapi.yaml` 由 architect 维护（开发阶段改契约先单独提 PR），迁移脚本由 backend-dev 维护，compose 由统筹者维护。
4. 派 `backend-dev`、`frontend-dev` 并行（各自 worktree，最多 2 个），`reviewer` 审 PR，DoD 第 4 条越权测试按 `x-roles` / `x-owner-check` 对照；`qa` 做示例库和 E2E 基线。
5. Sprint 末发起 **G3**：演示 + QA 报告 + 完成当量 R（Sprint 1 后按实测校准容量参数）。
6. 任务说明里写明：已推送分支不 rebase、每完成一块就提交；开工先验证架构 §7 与自己相关的"待核实"项。

## 待办
- ✅ 越权测试已进 PRD §2.3 和章程 §6 DoD（#14）。
- ✅ 契约扩展字段确为 `x-roles` / `x-owner-check`，与 reviewer.md 一致。
- #15 Maven Wrapper：Sprint 1 后端骨架时做。

## 备注
- 已改用公开仓库 `taoking/ai-bi-practice`，`main` 开了分支保护（含管理员）：必过检查 docs / backend / frontend / review-gate，禁止 force push。
- 同一账号不能 approve 自己的 PR，评审结论看 PR 评论里的 `VERDICT:` 行和 `review:pass` 标签；`review-gate` 检查把它变成了硬关卡。
- 立项阶段已用 PR #1 端到端验证：review-gate 拦截未评审合并 → 评审 PASS 后放行 → 新提交自动撤销 → 复审 → 合并。
- 本会话 agent 上下文经验：同一 PR 多轮修订续用同一 agent；新一批工作新开 agent（单个 agent 到 30 万 token 左右就该换）。
- 旧私有仓库已删除（#2 已关）。合并一律 `--author-email <noreply>`，见 CLAUDE.md。
- 提交作者统一用 GitHub noreply 邮箱（本仓库 git config 已设置）。
- `/agents` 向导已被 Claude Code 移除；验证项目 agent 是否加载：在本目录新会话里问"列出你可用的 subagent 类型"。

