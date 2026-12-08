# 架构决策索引

日期：2026-12-07。以下均为 PROPOSED 初稿，负责人尚未逐项确认。规格已有 MUST 是继承的硬边界，不因 ADR 提案状态而变为可选；DEFAULT 的具体选型不能写成已批准。

| ADR | 主题 | 状态 | 需要关闭的节点 |
|---|---|---|---|
| [001](ADR-001-storage-time.md) | PostgreSQL / MySQL 实验、时间粒度和容量 | PROPOSED | M0 核心路线；M1 时间语义 |
| [002](ADR-002-commit-protocol.md) | 锁序、事务隔离、幂等与承诺协议 | PROPOSED | M1 首个写事务前 |
| [003](ADR-003-availability-projection.md) | Bitmap/BitSet、缓存版本与回源 | PROPOSED | M2 前，M1 预留版本契约 |
| [004](ADR-004-solver-recovery.md) | CP-SAT、独立验证与最小扰动恢复 | PROPOSED | M2/M3 相应切片前 |
| [005](ADR-005-buffer-waitlist.md) | 固定缓冲、冻结与候补深度 | PROPOSED | M0 确认深度，M3/M4 确认规则 |
| [006](ADR-006-durable-jobs.md) | Outbox/Inbox、Job vs Temporal、Fencing | PROPOSED | M0 路线，M1 Outbox，M4 完整协议 |
| [007](ADR-007-agent-boundary.md) | Java/Python 状态所有权、IR 与工具协议 | PROPOSED | M0 运行边界；M4→M5 契约 |
| [008](ADR-008-security-consent.md) | 租户权限、审批/确认、Memory 撤销 | PROPOSED | M1 起，M3/M5 各规则前 |
| [009](ADR-009-evaluation.md) | 仿真、Benchmark、Agent Eval 口径 | PROPOSED | M0 环境/计划，后续实验前冻结 |

确认必须记录负责人原意、日期及确认范围；仅批准部分时保持剩余提案明确未定，不整体冒充批准。被替代时保留原 ADR 并关联新记录。决策包和风险对应关系见 [M0_REVIEW](../M0_REVIEW.md)。
