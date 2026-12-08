# 领域设计基线与开放语义

日期：2026-12-07；状态：M0 设计初稿，没有实际表、迁移、类或 API。字段完整基线和状态枚举以[交付书 §4](../MedSlot_项目研发交付书.md)为准，本文件解释聚合职责并列出实施检查点，不假装已落库。

## 1. 数据字典与归属

| 概念组 | 关键标识/数据与生命周期 | 权威及关系边界 |
|---|---|---|
| Tenant/Department、Principal/Patient/Staff | tenant_id、机构 timezone/status、可信主体与角色/业务身份 | Java；业务角色与可调度人员 Resource 分开；关联 tenant-aware |
| Resource/ResourceUnit、Qualification/Compatibility | kind/capability、unit_count、运营版本、有效资质、合法设备人员房间组合 | Java；患者也建独占时间资源；容量拆为固定单元 |
| Schedule/Maintenance | period、type、schedule_version | Java；开放/休息/维护和运营状态分开；影响承诺进入事故处理 |
| Quota/ConsumableLedger | 日期/渠道、capacity、reserved/committed/consumed、version | Java 计数/流水；库存不靠时间排斥，消耗事实不可取消回滚 |
| ExamDefinition/PolicyVersion、ExamOrder/Item | duration/prep/cleanup/buffer、依赖/间隔、生效范围、合法任务单 | Java；授权录入检查任务；患者/Agent 无权开具或删除必做项 |
| SchedulePlan | plan_id/digest、owner、constraint/policy/snapshot refs、expires_at | 不可变候选；内容变化生成新身份/摘要；候选不是承诺 |
| Hold/Appointment/ExamTask | hold_id、appointment_id、order_item_id、状态、版本、计划/实际时间 | Java；检查单项不能产生多个非法有效预约；Hold 前后任务归属在迁移时明确 |
| ResourceAllocation/ActualUsage | resource_unit_id、occupied_range、task/hold 关联；usage started/ended | Java；计划承诺与实际使用分离；实际开放使用禁止并发 |
| WaitlistEntry/Offer | filters、priority/顺序、chain_id、hold_id、expires_at | Java；邀请和预留一致；已有预约仅预留新增部分 |
| Incident/RecoveryPlan | 影响时段、事故版本、作用域、受影响对象、目标指标 | Java；故障硬状态先生效，恢复方案待必要同意后原子发布 |
| Approval/PatientConsent/ManualCase | digest、actor/scope/expiry、decision/version；assignee、resolution | Java；运营审批与患者同意不同；工单不能绕过事务规则 |
| Job/Attempt、Outbox/Inbox/Receipt | lease/fencing、dedupe/operation key、request digest、result ref | Java；任务执行权与业务资源冲突分别校验 |
| Notification/StreamEvent/Audit | object_version、stream sequence、actor、before/after、trace | Java；提交后通知、关键进度可重放，历史不伪删 |
| AgentRun/Constraint/Ledger/Checkpoint/Preference | run/action/version、确认/回执引用、预算、授权记忆状态 | Python 语义所有权；不替代 Java 业务权威；撤销/旧代次不能被旧快照复活 |

## 2. 时间和状态边界

正式区间统一 `[start,end)`、非空、有限，允许相邻。UTC/带时区时间戳存储，机构 IANA 时区解释日期；5 分钟搜索粒度仍为 DEFAULT。服务、准备、清理、缓冲按具体资源配置，不能把清理时间一律算为患者占用。跨日和 DST 按实际时长解释；保守网格损失可行点时不能报告完整范围无解。

主要状态迁移沿用规格 §4.4：Plan 的 PROPOSED/VERIFIED/SELECTED 不代表 Appointment CONFIRMED；Hold 从 HELD 到 CONFIRMED/EXPIRED/CANCELLED 单向终态；Appointment 履约状态与 recovery_status 独立；ExamTask 已开始/完成事实受保护。资源运营状态、排班、计划 allocation、实际 usage 分别建模。

Job 管执行领取、等待和接管；AgentRun 管语义阶段；工具 Ledger 管意图、未知和回执。不能用同一 status 混合这些状态，也不能用取消 Run 表示已经取消预约。

## 3. 从不变量到落地约束

| 规格不变量 | 拟落地点 | 首次验证 |
|---|---|---|
| INV-01/02 | Range 排斥 + 同租户关联；配额条件更新/流水；容量单元 | M1 真实 PG 迁移、并发、终态 SQL |
| INV-03/04/05 | 单库短事务、锁后时钟、合法状态迁移、原子替换和回执 | M1 多资源失败/过期/自身重叠改约 |
| INV-06/07 | 统一资源锁、安全状态复核、独立实际 usage 闸门 | M1 停机分配竞争；M3 实际开始竞争 |
| INV-08/09/11 | 任务保护、不可变 digest、版本与必要同意、独立 Verifier | M1 关键检查；M2/M3 全计划与恢复 |
| INV-10/12 | 稳定业务幂等身份、同事务回执、当前执行权/token 事务校验 | M1 丢响应；M4/M5 旧代次与工具恢复 |
| INV-13/14/15 | 可信身份/对象范围、权威结果核对、显式失败/未知/人工处理 | M1 起全程；M3/M4 工单完整闭环 |

范围约束是最后一道防线，不自动覆盖资质、排班、权限等业务规则。最终 DDL 要补充有限端点、状态/外键/有效任务归属，不能直接复制示意 SQL 充当完整模式。

## 4. 开放项

时间网格/非网格合法性、确认期限判定点、Hold 自版本变化、完整患者与任务数的恢复优先级、冻结与高影响阈值、授权/回执/日志保留矩阵均未定案；见 [风险清单](../M0_REVIEW.md)。首个相关迁移/API 前把已批准语义落实为契约和测试，再补充正式数据字典与状态迁移细节。
