# 系统联调验证记录 · D-INT-04 r1「现场履约、事故恢复与多方审批」

- **批次与范围**：`D-INT-04 r1`（[模块11前全系统业务联调方案 r4](../项目设计/模块11前全系统业务联调方案.md) §7；全部 4 组业务场景、23 项现场履约/事故恢复/多方审批/人工工单/显式结案操作）
- **日期**：2026-12-29
- **运行环境**：单一正式 `medslot-server` 运行于 **Linux Docker** 容器 `medslot-int04-server`（`maven:3.9.9-eclipse-temurin-21`，挂载 `medslot-solver-0.0.1-SNAPSHOT.jar` 与 `solver.cp` Linux OR-Tools 9.15 类路径），直连复用隔离库 `ms_int_20261229_int01`（`schema=medslot`）、Redis `16379` 与 RabbitMQ `45672`（5 条按 `runTag=20261229_int01` 隔离队列）；冷启 `/actuator/health=UP`、`GET /operations/summary={"postgres":"UP","rabbitmq":"UP","redis":"UP"}`。
- **前置合成初始化说明**：仓库无 `recovery_approval_policy` HTTP 管理入口，本批按 `RecoveryAuthorizationService.setApprovalPolicyForFixture` 等价 SQL 为租户 A 启用 `enabled=true, policy_version=1, mode='ALL_CHANGES_REVIEWED'`。
- **原始证据目录**：`backend/.verify-logs/d-int-04/`
- **接口覆盖台账**：[系统联调接口覆盖.csv](系统联调接口覆盖.csv)（本批新增 **23 / 23** `PASS`，累计 **`141 / 154`** 个 `/api` 操作 `PASS` + **4/5** 项非 `/api` 基础设施项 `PASS`，剩余 **13** 项 `NOT_RUN` 归属 `D-INT-05～06`）
- **生产源码变更**：**无（零 P0 / 零 P1 / 零新 P2 缺陷）**。

---

## 1. 四组真实 HTTP 业务联调与独立 PG 审计

### 组 1 · 现场履约、安全闸门、实际使用与 15s 缓冲延误识别（`01-g1-fulfillment.log` & `01b-g1-pg-audit.log`）

- **角色准备**：通过真实接口创建分派技师、未分派技师与两名不同 `OPERATOR` 账号（`op1`、`op2`，凭据写入忽略文件 `deploy/.secrets/int04_actors.json`）。
- **DAG 履约与安全闸门**：2 项依赖预约 `22ee4617-...`（Task A 60s/`buffer=15s` → `minGap=120s` → Task B 60s，含正耗材与日配额）及紧随缓冲后的 Task Q `569806df-...`（`08:28:15-08:29:15Z`）：
  - `GET /exam-tasks` 对 `PATIENT` 返回 `403`，签到后返回分派技师的 `WAITING` 任务；
  - 未签到 `start` `409`、未分派/患者 `start`/`complete` `403/409`、前驱未完 `start` Task B `409`；
  - Task A `check-in`（含重放）→ `start`（含重放）；在检期间（`IN_SERVICE`）正常取消被拒 `409`，**`INV-07`** 并发 `start` Task Q 被拒 `409`；
  - Task A `complete`（含重放）后 **`INV-08`** 不可改约 `409`，且 Task B `start` 在 `08:30:01Z` 被精确拒收 `409 DEPENDENCY_NOT_READY`（严格按 Task A 实际完成 `08:28:21.643Z + 120s = 08:30:21.643Z` 计算）；待间隔满足后完成 Task B，预约达 **`COMPLETED v4`**。
- **固定缓冲与延误识别（`F08-08/09`）**：15s 缓冲内（`08:28:05Z`）零误触发；越过缓冲后 `DelayImpactBackgroundScanner` 自动检测并写入：
  - `exam_task_delay_impact`：精确 `extension_start=2026-12-29 08:28:15+00`（`PREDICTED_RISK` `08:28:20.207`、`ACTUAL_CONFLICT` `08:28:21.643`）；
  - 自动 `EXAM_OVERRUN` 事故：`68572831-8cff-4a20-b566-69c20fc706a6`（`reported_at=08:28:15.896Z`）；Task Q 标 `AT_RISK`。
- **PG 审计（`PG_AUDIT_G1_EXIT=0`）**：`actual_usage` **6 条不可变闭环行**（Task A/B 各 3 主体，`protected_until` 精确）；`stock_balance reserved=1/consumed=1 v4`；`quota_balance` `CONSUMABLE held=1/used=1`、`EQUIPMENT/ROOM/STAFF held=1/used=2`。

### 组 2 · 设备停机事故、即时阻断、Linux Docker CP-SAT 恢复求解与 SSE（`02-g2-g3-incident-publish.log` & `02b-g2-g3-pg-audit.log`）

- **硬约束尊重实证（首次运行）**：当 P、Q 显式锁定 `requiredEquipmentIds=[EQ1]` 时，Linux OR-Tools CP-SAT 子进程（`LINUX_CPSAT_SUBPROCESS:pid=2883: statusReason=OPTIMAL`）严格遵守硬约束未非法移至 `EQ2`，诚实返回 `MANUAL_REQUIRED`。
- **正常 EQ1→EQ2 恢复链路**：让 `EQ2` 开放 `09:40-11:00`、P/Q 自然落入 `EQ1`（`09:00-09:10`/`09:20-09:30`）：
  - `POST /incidents` 对 `PATIENT` 返回 `403`，`op1` 上报 `96cd663f-...`（`201`，同键重放返回同一 `incidentId`）；
  - **`INV-06` 即时阻断**：`EQ1` 立即置 `UNAVAILABLE`，未等求解对 `EQ1` 新建 `POST /holds` 立即拒 **`409`**；
  - `GET /incidents` 与 `GET /incidents/{id}` 验证背景 Worker 完成分析（`gen=1, groupStatus=INPUT_READY, workState=COMPLETED`，`inbox_event` 中 `incident-recovery-analyzer=20`）；
  - **`POST .../recovery-plans` + Linux CP-SAT**：`b407b4b3-...` 返回 **`READY | OPTIMAL | plans=3 | proof=LINUX_CPSAT_SUBPROCESS:pid=4266:`**（后续重新求解 `7610362b-...` 为 `pid=4391`）；
  - **恢复进度 SSE**：`GET .../recovery-plans/{jobId}/events` 返回 `RECOVERY/b407b4b3-.../3` 帧、`Last-Event-ID` 续传返回 **`204`**、`PATIENT` 越权 **`403`**。

### 组 3 · 双人运营审批、患者同意、事实漂移整批保旧与多预约原子发布（`02-g2-g3-incident-publish.log` & `02b-g2-g3-pg-audit.log`）

- `POST/GET /recovery-reviews`、`GET /recovery-reviews/{id}` 正常（`PATIENT 403`）；对已审批方案重复提交返回 `409 PLAN_ALREADY_REVIEWED`。
- **双人职责分离与缺同意阻断**：发起人 `op1` 自批拒 `403/409`；`op2` `APPROVE` 后未集齐患者同意调用 `commit` 必拒 `409`。
- **患者拒绝与跨人隔离**：P/Q 调 `GET /me/recovery-consents` 与详情，`P` 越权读/决策 `Q` 返回 `403/404`；P 在 Review #1 选 `DECLINE` 后 `commit` 拒 `409`，Review #1 终态 **`DECLINED v3`**。
- **事实漂移整批保旧（`INV-09`）**：Review #2 获 `op2 APPROVE` + P/Q 全部 `ACCEPT` 后，将 `EQ2` 置 `UNAVAILABLE` → `commit` 拒 **`409`**，原预约 P/Q 仍为 `v1` 零变更，Review #2 终态 **`STALE v4`**（后恢复 `EQ2 AVAILABLE`）。
- **正常多预约原子发布**：Review #3（`82105fa1-...`）完成 `op2 APPROVE` + P/Q `ACCEPT` → `commit` **`200`**（同键重放 **`200`**，`commitId=cd3f3a46-...`，`emittedResourcesReleased=true`）。
- **PG 审计（`PG_AUDIT_G2G3_EXIT=0`）**：两张预约同步 `CONFIRMED v2`（`RESCHEDULE/RECOVERY/APPLIED 1->2`）；`active_allocs=6`、`guards_total=8`、`stock_balance reserved=2/consumed=0`；**`EQ1 held=0`、`EQ2 held=2`、`CONSUMABLE held=2`**；两名患者均收到 **`RECOVERY_RESULT`（`topic_seq=2, correction_of=t`）**。

### 组 4 · 人工处置工单、资源授权恢复与事故显式结案（`03-g4-cases-resolve.log` & `03b-g4-pg-audit.log`）

- **单机 `MANUAL_REQUIRED` 人工工单闭环**：独立无替代设备 `EQ_solo`（`1046a0b2-...`）停机后求解返回 **`MANUAL_REQUIRED | plans=0`** 并自动生成 `recovery_case` `115cac8a-...`；`GET /recovery-cases` 与详情对 `PATIENT` 返回 `403`。
- **`F10-18` 结案守卫与设备授权恢复**：存在未结工单时 `resolve` 被拒 **`409`**；故障设备未自动恢复 `AVAILABLE`；`PATIENT` / `EXAM_STAFF` 调 `resource-recovery` 拒 **`403`**；`op1` 分阶段 `RECOVERY_PENDING -> AVAILABLE` 后设备恢复 `AVAILABLE`（`groupGeneration` 推进至 `3`）。
- **工单核验闭环与显式结案**：
  - 患者 M 取消预约后，工单 `115cac8a-...` 经 `ASSIGN (1->2) -> ACCEPT (2->3) -> CLOSE (PATIENT_CANCELLED, 3->4)` 闭环；
  - 错传 `reviewId` 关单 `G2/G3` 遗留工单被精确拦截 **`409 UNVERIFIED_RESOLUTION_EVIDENCE`**，改传真实 **`commitId=cd3f3a46-...`** 后两张工单均闭环 `CLOSED (RECOVERY_COMMITTED, v4)`；
  - 单机事故 `324b687a-...`（`s1=200, s2=200` 同键重放）与 `G2/G3` 事故 `96cd663f-...` 均显式置 **`RESOLVED | fact_version=4 | generation=3`**。
- **PG 审计（`PG_AUDIT_G4_EXIT=0`）**：3 台设备均 `AVAILABLE v7`，3 张工单均 `CLOSED v4`，`solo_active_alloc=0`，`g1_completed_tasks=2`（历史已完成事实完整保留）。

---

## 2. 边界说明与清理

- **可复用谱系**：非敏感 ID 详见 `backend/.verify-logs/d-int-04/int04-state.json`。
- **已知边界**：组 1 自动产生的 `EXAM_OVERRUN` 事故 `68572831-...` 保留为 `OPEN` 供后续追溯/演示（未干扰组 2～4）；`RecoveryBatchCommitted` / 1 条 `RecoverySolveQueued` 属无后续消费者或已结束状态；`recovery_approval_policy` 为无 HTTP 管理入口的合成前置 SQL 初始化。
- **清理与边界**：已停止并删除临时容器 `medslot-int04-server`，`PORT_18080_NO_LISTENER`；保留 PG/Redis/MQ 共享容器与 `ms_int_20261229_int01`。未改动任何生产源码、迁移、方案区或 ADR，未执行 `D-INT-05～06`、模块 11 或 Git 提交/推送/重置。