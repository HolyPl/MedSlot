# MedSlot

医疗检查多资源协同预约与动态履约平台，以 Java 权威业务服务为主，单领域 Agent 为辅。围绕多资源原子预约、时间索引、组合调度与最小扰动恢复、可靠工作流、求解器增强型 Agent 五个核心主题，交付同一个完整产品。

## 当前状态

2026-12-08：处于 M0 规格审查与工程规划阶段，已形成后端开发手册及三个执行 Agent 的分工。仓库尚未初始化 Git；尚无业务源码、构建配置、数据库迁移、容器配置或自动化测试。文档交付不代表 M0 工程已验收。

当前先完成全部后端，不安排前端开发；通过 REST/SSE、脚本和权威数据库终态验证业务闭环，前端后续安排。Java、Redis、WSL、Docker 已由负责人说明存在，优先使用 Docker 隔离依赖；版本/可用性尚未验证，需要手动配置时停止相关执行并反馈。数据库和模型凭证不写入仓库。

指定远端：[HolyPl/MedSlot](https://github.com/HolyPl/MedSlot)。2026-12-08 安装并授权 ChatGPT Codex Connector 后，已确认私有仓库、默认分支 main、读写权限及上传前空分支列表。本次按负责人授权通过连接器上传项目文档；本地目录仍未初始化 Git，后续执行窗口须对齐远端基线。

## 文档入口

1. [协作、教学及交付纪律](AGENTS.md)
2. [权威项目交付书](docs/MedSlot_项目研发交付书.md)
3. [M0 业务理解、风险与待确认事项](docs/M0_REVIEW.md)
4. [开发任务与验收清单](docs/DEVELOPMENT_PLAN.md)
5. [拟定架构与模块依赖](docs/ARCHITECTURE.md)
6. [评测与故障验证计划](docs/EVALUATION_PLAN.md)
7. [当前进度](docs/PROGRESS.md)及[267 项需求追踪](docs/progress/requirements.md)
8. [领域设计基线](docs/domain/BASELINE.md)、[ADR 索引](docs/adr/README.md)
9. [中文学习路线](docs/learning/README.md)及[工程日志](docs/ENGINEERING_JOURNAL.md)
10. [后端开发手册与三 Agent 启动指令](docs/DEVELOPMENT_HANDBOOK.md)，[A](docs/progress/agent-a.md) / [B](docs/progress/agent-b.md) / [C](docs/progress/agent-c.md) 工作记录

交付书将在 M0 工程初始化任务中无损迁移到 `docs/PROJECT_SPEC.md`，同时更新引用；当前链接指向真实存在的唯一规格，尚未迁移，也不维护第二份副本。

## 启动和测试

目前没有可执行的项目启动、构建或测试命令。后续命令方案与前置条件见 [M0 任务](docs/DEVELOPMENT_PLAN.md)，实际执行通过后才在本节公布。当前不需要模型密钥，不访问现有数据库，也不安装或升级依赖。

所有演示和评测使用合成数据；业务范围与非目标以交付书为准。
