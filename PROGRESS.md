# 进度

新会话接手：在本目录启动，先读本文件和 [CLAUDE.md](CLAUDE.md)，再 `gh issue list` / `gh pr list` 看看板。

## 当前状态
- 阶段：**A 立项 ✅ 完成** → 下一步 **B 方案探索**
- 进行中的 issue / PR：无

## 阶段进度
| 阶段 | 内容 | 状态 |
|---|---|---|
| A 立项 | 章程、CLAUDE.md、5 个 agent 定义、settings、PR/issue 模板、CI 骨架、GitHub 仓库、标签 | ✅ 2026-11-30（CI 绿；三个 issue 模板已被识别；仓库公开 + 分支保护 + review-gate） |
| B 方案探索 | 全量功能清单、方案选项对比、取舍与版本方案 + 评审意见 | ⬜ |
| G1 | 取舍定版本 | ⬜ |
| C 设计 | PRD、架构、数据模型、openapi.yaml、ADR | ⬜ |
| G2 | 设计评审 | ⬜ |
| D Sprint | 见 docs/05-迭代/ | ⬜ |
| G4 / E | 发布 v1.0 | ⬜ |
| F | 变更与演进 | ⬜ |

## 下一步：B 方案探索怎么做
1. 派 `architect`：写 `docs/01-方案探索/全量功能清单.md` 和 `方案选项对比.md`（参考上级知识库 `../`）。
2. 派 `reviewer`：审这两篇，挑遗漏和站不住的推荐，意见追加到文末"评审意见"。
3. 派 `architect`：根据评审意见修订，再写 `取舍与版本方案.md`（2～3 套版本方案 + 路线图 + 推荐）。
4. 统筹者汇总，用 AskUserQuestion 发起 **G1**。用户此前的倾向（作为默认候选）：Java + Vue；首版做"数据源 → 数据集 → 图表 → 仪表盘"。
5. 每一步记调度日志。

## 备注
- 已改用公开仓库 `taoking/ai-bi-practice`，`main` 开了分支保护（含管理员）：必过检查 docs / backend / frontend / review-gate，禁止 force push。
- 同一账号不能 approve 自己的 PR，评审结论看 PR 评论里的 `VERDICT:` 行和 `review:pass` 标签；`review-gate` 检查把它变成了硬关卡。
- 立项阶段已用 PR #1 端到端验证：review-gate 拦截未评审合并 → 评审 PASS 后放行 → 新提交自动撤销 → 复审 → 合并。
- 待产品负责人：手动删除旧私有仓库 `taoking/ai-bi-workflow`（#2）。
- 提交作者统一用 GitHub noreply 邮箱（本仓库 git config 已设置）。
- `/agents` 向导已被 Claude Code 移除；验证项目 agent 是否加载：在本目录新会话里问"列出你可用的 subagent 类型"。
