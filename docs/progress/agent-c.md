# Agent C 工作与交接记录

更新：2026-12-08。角色：C4 可靠工作流、Python C5 Agent 服务、通知/SSE。依据[开发手册第 5–7 节](../DEVELOPMENT_HANDBOOK.md)。当前为分配计划，没有执行窗口领取、实际运行、revision 或故障实验。

| 工作包 | 当前状态 | 下一动作/上游 |
|---|---|---|
| C0 | NOT_STARTED | 对齐 Outbox/Job/Fence/Java-Python/CI 提案，根工程/Compose 由 A 集成 |
| C1 | NOT_STARTED | G0 后 Outbox/Inbox 与投递消费基础，先支撑 A2 同事务写 |
| C2 | NOT_STARTED | C1 后最小定时/执行权，再完整 Job/等待/接管；向 A/B 提供事务保护协议 |
| C3 | NOT_STARTED | C1/C2+A/B 真实事件，通知与持久 SSE/快照/权限 |
| C4 | NOT_STARTED | Schema/IR 纯测试可提前，真实求解工具依赖 G3 |
| C5 | NOT_STARTED | C2/C4+A2/A3 回执/授权、G3 后 Runtime/Ledger/Checkpoint/写工具恢复 |
| C6 | NOT_STARTED | C4/C5 事实边界后 Memory/偏好授权/撤销 |
| C7 | NOT_STARTED | 各包持续预算/授权/观测/故障，最后 R4 与系统级治理 |
| C8 | NOT_STARTED | G5 及已完成后端切片后做 R5/联合演示，向 G6 提供证据；真实模型配置/费用/授权另核对 |

待接收：A 的身份/授权/写事务/回执，B 的真求解/诊断/模拟/Plan。待交付：事件/Job/定时/执行代次/等待、Run/工具协议、进度/通知和 Agent 状态恢复。Python 只写自己状态，未知先查 Java 回执；三个研发 Agent 不改变单领域产品边界。

每包追加基线、契约版本、命令/退出码/故障窗口/终态证据、教学/移交。其他线自担其测试，C 不集中替所有人补测。当前全部业务/模型测试 NOT RUN；Docker/原生库/模型配置需手动处理时停相关路径反馈；不做前端。
