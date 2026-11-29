# 05 实践：AI 多 agent 协作开发 BI 系统

用一个 BI 系统做载体，演练真实项目的开发流程。**重点是工作流**：角色分工、方案取舍、版本规划、并行开发、代码评审、测试验收、需求变更与迭代。

- GitHub：`taoking/ai-bi-workflow`（公开）
- 规则：[项目章程](docs/00-项目章程.md)
- 进度与交接：[PROGRESS.md](PROGRESS.md)
- AI 协作约定：[CLAUDE.md](CLAUDE.md)

## 角色
| 角色 | 担任 |
|---|---|
| 产品负责人 | 用户（只在关口拍板） |
| 统筹者 | 主会话 |
| 架构师、后端开发、前端开发、评审、QA | `.claude/agents/` 下的项目 agent |

## 流程
```
A 立项 → B 方案探索 →【G1 取舍定版本】→ C 设计 →【G2 设计评审】
→ D Sprint×N（每个 Sprint 末【G3 验收】）→【G4 发布】→ F 变更与演进
```

## 目录
- `docs/00-项目章程.md`：角色、关口、DoD、分支/PR 规范
- `docs/01-方案探索/`：全量功能清单、方案选项对比、取舍与版本方案
- `docs/02-规划/`：版本规划
- `docs/03-设计/`：PRD、架构、数据模型、OpenAPI 契约
- `docs/04-决策/`：ADR
- `docs/05-迭代/`：每个 Sprint 的计划、实际、复盘
- `docs/06-变更/`：需求变更单
- `docs/07-工作流/`：[关口记录](docs/07-工作流/关口记录.md)、[agent调度日志](docs/07-工作流/agent调度日志.md)、[工作流手册](docs/07-工作流/工作流手册.md)
- `backend/`、`frontend/`、`e2e/`、`deploy/`：G1 后创建

## 怎么开始
在本目录启动 Claude Code（这样项目 agent 和 CLAUDE.md 才会加载），让它读 PROGRESS.md 接着做。
