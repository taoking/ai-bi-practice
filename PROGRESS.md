# 进度

新会话接手：在本目录启动，先读本文件和 [CLAUDE.md](CLAUDE.md)，再 `gh issue list` / `gh pr list` 看看板。

## 当前状态
- 阶段：**v1.0 已发布（G4 2026-12-07）**，下一阶段 F「变更与演进」待启动。Sprint 4 记录见 [Sprint-4.md](docs/05-迭代/Sprint-4.md)，关口决策见 [关口记录](docs/07-工作流/关口记录.md)。
- **G3（Sprint 4，2026-12-07）**：通过。计划 17.75 当量全部完成，v1.0 累计 73.25 / 73.25，R = 1.0。标准版 63 项全部交付，用了 4 个 Sprint（上限 6）。#216（P2 bug）豁免「0 未决产品 bug」。
- **G4（2026-12-07）**：发布 v1.0。打 git tag `v1.0.0` 并建 GitHub Release（附 CHANGELOG）。镜像不推 GHCR，由使用者按 `docker-compose.release.yml` 本地构建。
- **遗留**：9 个 P2 小项转入 Milestone `v1.1`，包括 `#155`、`#131`、`#126`、`#9`、`#8`、`#89`、`#85`、`#216`、`#217`。
- **演示环境**：本机 `aibi`（`http://localhost:18100`）已按 main 重建，元数据库卷从 v5 自动升到 v6。不用时 `docker compose stop`，**不要** `down -v`。
- **本机镜像**：`aibi-backend:v1.0.0`、`aibi-frontend:v1.0.0` 构建自 `c39396f`。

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
| F | 变更与演进 | ⬜ |

## 下一步：F 变更与演进
0. **先确认 v1.0 已发布**：用 `git ls-remote --tags origin v1.0.0` 和 `gh release view v1.0.0` 检查。tag 和 Release 应在收尾 PR #224 合入后，打在它的合并提交上。如果还没有，先补上：`git tag -a v1.0.0 <合并提交> -m "v1.0.0"`，`git push origin v1.0.0`，再 `gh release create v1.0.0 --notes-file <CHANGELOG 中 1.0.0 一节>`。
1. 产品负责人确定 F 阶段的目标，比如演练一次需求变更，或者排 v1.1 的 Milestone。
2. v1.1 的候选项是 Milestone `v1.1` 里的 9 个 P2，以及 PRD 中标为 v1.1 的功能（如 AC-08 审计日志）。
3. 需求变更先交 architect 做影响分析，经 CR 关口拍板后再拆单。

## 未决与遗留
- **#89**（后端 P2，Milestone `v1.1`）：累计评审建议含 MariaDB `@@version_comment`、MySQL 错误原文清洗客户端 IP、PG NaN/Infinity 与超范围年份、PG DATE 截断 Pacific/Apia 偏移、负偏移时区用例、Jackson `USE_BIG_DECIMAL_FOR_FLOATS`、`SpecToIr` `fieldsById()` O(1)、`listSourceColumns` / `previewSourceTable` 注解校验与单语句 `LEFT JOIN`。
- **其余 P2 小项**（均在 Milestone `v1.1`，另有 `#216` 饼图标签 HTML 转义、`#217` 饼图半径按容器宽度切换）：`#155`（CI 缺工程文件应失败）、`#131`（review-gate 文档部分）、`#126`（`test_check_spec_samples.py` 等收尾）、`#85`（`LogSafeExceptions` 脱敏单测）、`#9`、`#8`。
- **GitHub Actions 偶有延迟**：加标签后 review-gate 运行可能晚几分钟创建，或 PR 漏触发检查；先等，再 `gh run rerun`，不要推空提交（会让评审失效）。
- **本机未跟踪文件**：仓库根有历史审查笔记 `plan.md`（未入库），提交时请按目录精确 `git add`，避免误提交。

## 备注
- 本机演示环境：compose 项目 `aibi`，`http://localhost:18100`，配置在仓库根 `.env`（已被 `.gitignore` 忽略）。不用时 `docker compose stop`；**不要** `down -v`。
- 本机网络慢：Docker Hub、npm 偶尔超时，镜像都在本地时 E2E 用 `E2E_PULL=never`。
- 公开仓库 `taoking/ai-bi-practice`，`main` 分支保护（含管理员）：必过检查 `docs` / `backend` / `frontend` / `e2e` / `review-gate`（来源锁 GitHub Actions `15368`），禁止 force push。
- 合并一律 `gh pr merge <号> --squash --delete-branch --author-email 12207705+taoking@users.noreply.github.com`，合并后确认 `MERGED` 再清 worktree 与派下游。
- 提交作者统一用 GitHub noreply 邮箱（本仓库 git config 已设置）。
