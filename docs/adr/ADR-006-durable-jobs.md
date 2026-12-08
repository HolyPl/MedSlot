# ADR-006 可靠事件与持久化任务协调

- Status：PROPOSED；日期：2026-12-07。
- 关联：C4，F06/F07/F10/F13/F15/F16/F17；[规格 §10](../MedSlot_项目研发交付书.md)。
- 决策者确认：负责人待确认；自研 Job + RabbitMQ 为 DEFAULT。

## Context

候补、过期回收、事故和 Agent 会等待/重启；进程内定时器或单靠 MQ 无法保存执行事实，重复投递与旧 Worker 复活必须被治理。

## Decision 提案

Java 轻量 Job Coordinator + PG job/attempt/event；RabbitMQ 只负责事件/唤醒。Outbox 与业务写同事务，Publisher 领取后事务外发布/Confirm；Inbox 与受保护本地副作用同事务，提交后 ACK。Job 领取递增 token、当前代次续租，持久到期时间和扫描补漏，有限退避/失败持久化。

Fencing 在权威业务写事务验证当前身份/token/状态/必要租约；取消/审批撤销/事故新版本可使旧结果失效。相同副作用重试保留 operation key。等待审批/用户时持久等待键并释放线程/计算资源。M1 就有必要 Outbox/回执，M4 完善投递和故障路径。

## Alternatives

Temporal 提供成熟持久执行，但引入额外服务和运维/学习；应比较工程成本。进程内调度不能独立恢复，MQ-only 丢失任务权威。禁止发展为 BPMN 或通用任意 DAG 产品。

## Consequences

自研要承担租约、扫描、重试、等待、清理和故障验证成本；不承诺通用端到端 Exactly Once。Broker 故障由持久 Outbox/任务扫描恢复，外部非幂等副作用仍可能未知。

## Evidence 与验证

尚无实现。M4 在提交→发布、发布→本地标记、消费提交→ACK、A 失租→B 接管→A 恢复等窗口精确注入，查 INV-10/12/14/15；加入 MQ 停机、定时扫描和 SSE 重放，形成 R4。
