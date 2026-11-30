# 进度

新会话接手：在本目录启动，先读本文件和 [CLAUDE.md](CLAUDE.md)，再 `gh issue list` / `gh pr list` 看看板。

## 当前状态
- 阶段：**C 设计 进行中**（G1 ✅ 标准版 63 项，上限 6 个 Sprint）
- 进行中的 issue / PR：#12 架构、数据模型、openapi.yaml（architect 写作中）；#14 DoD 越权测试 ✅（PR #16）；#15 Maven Wrapper（Sprint 1 骨架时做）；#8 CI 邮箱检查、#9 check_links 外链提示（P2，未排期）
- v1.0 定稿见 [docs/02-规划/版本规划.md](docs/02-规划/版本规划.md)；GitHub Milestone `v1.0`

## 阶段进度
| 阶段 | 内容 | 状态 |
|---|---|---|
| A 立项 | 章程、CLAUDE.md、5 个 agent 定义、settings、PR/issue 模板、CI 骨架、GitHub 仓库、标签 | ✅ 2026-11-30（CI 绿；三个 issue 模板已被识别；仓库公开 + 分支保护 + review-gate） |
| B 方案探索 | 全量功能清单、方案选项对比、取舍与版本方案 + 评审意见 | ✅ 2026-11-30（PR #7，评审三轮：必须 3 → 2 → 0） |
| G1 | 取舍定版本 | ✅ 2026-11-30（10 题全选推荐：标准版 + 砍线，上限 6 个 Sprint） |
| C 设计 | PRD、架构、数据模型、openapi.yaml、ADR | 🔄 第 1 批 PRD + ADR ✅（PR #13，评审 4 轮，第 3 轮升级后定向复审通过）；第 2 批 #12 进行中 |
| G2 | 设计评审 | ⬜ |
| D Sprint | 见 docs/05-迭代/ | ⬜ |
| G4 / E | 发布 v1.0 | ⬜ |
| F | 变更与演进 | ⬜ |

## 下一步：C 设计怎么做
1. ✅ 已开 #11（PRD + ADR）、#12（架构、数据模型、openapi.yaml），挂 Milestone `v1.0`。
2. ✅ 派 `architect` 第 1 批：PRD（用户故事 + 验收标准，覆盖 v1.0 的 63 项，含通用验收标准"写接口角色校验 + 越权测试"）+ ADR（组件版本、IR 只在后端、小构造器、会话认证、持久层、只读检测）。
3. ✅ 派 `reviewer` 审第 1 批。
4. 🔄 派 `architect` 第 2 批：架构、数据模型、`docs/03-设计/openapi.yaml`（含图表规格 JSON Schema、错误码表）。契约是共享文件，C 阶段唯一负责人是 architect。
5. 派 `reviewer` 审第 2 批，重点看"开发 agent 能不能直接照着做"、契约与 PRD 一致。
6. 统筹者汇总，用 AskUserQuestion 发起 **G2**。
7. 任务说明里写明：已推送的分支不要 rebase，跟进 main 用 `git merge origin/main`；每写完一篇就提交。

## 待办
- ✅ 越权测试已进 PRD §2.3 和章程 §6 DoD（#14）。
- 如果 #12 契约里的扩展字段名不是 `x-roles` / `x-owner-check`，同步改 `.claude/agents/reviewer.md`。
- #15 Maven Wrapper：Sprint 1 后端骨架时做。

## 备注
- 已改用公开仓库 `taoking/ai-bi-practice`，`main` 开了分支保护（含管理员）：必过检查 docs / backend / frontend / review-gate，禁止 force push。
- 同一账号不能 approve 自己的 PR，评审结论看 PR 评论里的 `VERDICT:` 行和 `review:pass` 标签；`review-gate` 检查把它变成了硬关卡。
- 立项阶段已用 PR #1 端到端验证：review-gate 拦截未评审合并 → 评审 PASS 后放行 → 新提交自动撤销 → 复审 → 合并。
- 旧私有仓库已删除（#2 已关）。合并一律 `--author-email <noreply>`，见 CLAUDE.md。
- 提交作者统一用 GitHub noreply 邮箱（本仓库 git config 已设置）。
- `/agents` 向导已被 Claude Code 移除；验证项目 agent 是否加载：在本目录新会话里问"列出你可用的 subagent 类型"。

