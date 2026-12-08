# ADR-007 Java 与 Python Agent 的状态和工具边界

- Status：PROPOSED；日期：2026-12-07。
- 关联：C4/C5，F11–F15/F18；[规格 §5.1、§10.4、§11](../MedSlot_项目研发交付书.md)。
- 决策者确认：负责人待确认；Java/Python 分工、轻量 Runtime 仍为 DEFAULT。

## Context

自然语言需求要编译成约束，正式预约要可恢复且受授权约束；双语言状态持久化不能竞争管理同一执行生命周期。

## Decision 提案

Java 管业务事实及 Job 执行权；Python 管 AgentRun 语义、IR、Transcript、Ledger、Checkpoint 和授权偏好，通过受控接口协调等待/取消/接管。Python 用独立 schema/最小权限账号，只能写自己状态；旧 token 也不能推进 Python 状态，具体校验协议在 M4→M5 契约测试固定。

固定工具注册表 + Schema/Pydantic/Java DTO，包含副作用、权限、期限、预算和重试规则。IR 修改有 expectedConstraintVersion、来源和修改权；What-if 只模拟。账本先写意图和稳定 operation key，再调 Java；未知先查权威回执再恢复。写工具在 Java 事务内复核 token、Plan/digest 和用户确认。

## Alternatives

全 Java 可减少部署和契约成本，应保留取舍讨论；引入通用 Agent 框架未必解决业务授权/回执协议；自由多 Agent、RAG、动态 MCP 均不在范围。

## Consequences

双语言引入协议、版本和两个状态写入点的恢复成本。不能依赖跨语言本地事务；以可重放事件/幂等请求/权威回执对齐。模型输出和工具文本不是权限依据，Checkpoint 不授予新权限。

## Evidence 与验证

未实现。M5 验证 Java 提交后丢响应、Python 持久化前崩溃、WAITING_USER 重启、取消 Run 与旧工具竞争、IR 补丁版本冲突、预算及记忆撤销。假模型只测协议，真实效果另做 R5。
