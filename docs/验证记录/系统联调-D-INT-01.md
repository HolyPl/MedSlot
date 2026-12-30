# 系统联调验证记录 · D-INT-01 r1「整服冷启动与首次预约」

- **批次与范围**：`D-INT-01 r1`（[模块11前全系统业务联调方案 r1](../项目设计/模块11前全系统业务联调方案.md) §1、§2、§4；仅执行本批，未启动 `D-INT-02～06` 与模块 11）
- **日期**：2026-12-29
- **runTag**：`20261229_int01`
- **基线快照**：分支 `main`，`HEAD=bdfd152`，工作区脏文件数 `137`（详单见 `backend/.verify-logs/d-int-01/00-git-dirty.log`）
- **原始证据目录**：`backend/.verify-logs/d-int-01/`
- **全接口覆盖台账**：[系统联调接口覆盖.csv](系统联调接口覆盖.csv)（**43 / 154** 个 `/api` 操作实测 `PASS`，另含 `health`/`api-docs`/MQ 3 项非 `/api` 基础设施 `PASS`；其余 **111** 项 `NOT_RUN` 按 §4 归入 `D-INT-02～06`；三态合同核对 `101/139 ⊆ 108/148 ⊆ 114/154 == live 114/154`）

---

## 1. 环境隔离、构建与可复用启动方式

| 组件 | 隔离配置 / 实际状态 | 说明 |
|---|---|---|
| JDK / 构建 | Java `21.0.7`，Maven Wrapper `3.9.9` | `medslot-server-0.0.1-SNAPSHOT.jar`（`01-build.log`，`4.7s`，`BUILD_EXIT=0`）；CLI 需先 `install`（见缺陷 `INT-01-01`） |
| PostgreSQL | `medslot-a-postgres-1` (`127.0.0.1:55432`)，独立库 **`ms_int_20261229_int01`**，`schema=medslot` | PG `17.9`；未碰共享 `medslot` 库；Flyway **61 条迁移（V1～V62，历史无 V33），0 失败** |
| Redis | `medslot-redis-d-redis-1` (`127.0.0.1:16379/0`) | 前缀 `ms:int:20261229_int01:f19` / `ms:int:20261229_int01:wl`；无全局清理；PID1 `redis=UP`，PID2 冷启未触发高成本调用前显示 `DEGRADED`（见 `INT-01-02`） |
| RabbitMQ | `medslot-mq-a-rabbitmq-1` (`127.0.0.1:45672`)，`user=medslot`，密码静默读 `deploy/.secrets/mq_password` | 独立前缀队列：`ms.int.20261229_int01.ro.agent.ready.queue`、`ms.int.20261229_int01.exp.hold-expiry.v1.<tenantA>`、`ms.int.20261229_int01.wl.release.queue`、`ms.int.20261229_int01.notice`。**说明**：`IncidentMqPipeline` 无独立前缀配置项，固定使用 `medslot-<schema>`（即 `medslot-medslot.incident.queue`），启动前核实该队列无历史消费者与流量 |
| 独立服务进程 | `127.0.0.1:18080`，Profile `identity,dev-openapi`，9 项开关全部显式 `true` | PID 1 = **`31916`**（6.154s 就绪）；PID 2 = **`7076`**（6.779s 就绪）；联调结束后均已停止，保留数据库与脚本 |
| Python Agent | 仓库 `agent/.venv` 隔离子进程（无付费模型调用） | 真实由 `AgentReadOnlyWorker` 触发执行并产出 `TRIAL_READY` |
| Linux Docker CP-SAT | **NOT RUN（留 D-INT-02）** | 本批仅单任务普通预约链路，未强制复杂 CP-SAT |
| 前端 UI | **UI NOT RUN（交 C）** | 仓库根无 Vue 前端工程，不阻塞后端联调 |

### 可一键复用启动与复验脚本（无硬编码秘密）

- **本地凭据**：`deploy/.secrets/int01_creds.json`（已被 `.gitignore` 第 10 行忽略，未入库、未打印）
- **启动服务脚本**：`backend/.verify-logs/d-int-01/Start-IntServer.ps1`（静默读取 `deploy/.secrets/pg_password` 与 `mq_password`）
  ```powershell
  Set-ExecutionPolicy -Scope Process -ExecutionPolicy Bypass
  & '.\backend\.verify-logs\d-int-01\Start-IntServer.ps1' -DbName 'ms_int_20261229_int01' -RunTag '20261229_int01' -Port 18080 -Foreground
  ```
- **真实 HTTP 联调客户端**：`backend/.verify-logs/d-int-01/run_int01.py`（已同步修正全部真实字段名，含 `full` 与 `restart_verify` 模式）

---

## 2. 六步真实 HTTP 业务链路结果

| 步骤 | 核心操作 | 实际结果与关键断言 | 证据 |
|---|---|---|---|
| 初始化 | `InitializeTenant` 建 A/B 租户 | A 首次 `exit=0`（`c1334291-24f0-47a8-8bcc-ae5fc6f059d3`）；A 同输入重跑 `exit=0` 返回同 UUID；A 异密码冲突 `exit=1` 未重置凭据；B 首次 `exit=0`（`e0eca12a-5a12-4d76-9feb-2964f6cbdfc1`）；`FLYWAY_SUMMARY=61|1|62|0` | `02-init-tenants.log` |
| 1 认证与隔离 | 登录 A/B、`me`、跨租户、`logout`、审计、建科室/技师/患者 P&Q 及账号 | B 访问 A `403`；B `logout` `204` 后旧令牌重放 `401`；PG `auth_event=19` | `03-run-steps1-5.log`、`05-pg-audit.log` |
| 2 配置与任务单 | 1 检查（无耗材）、单容量 EQ/ROOM/STAFF、能力/资质/兼容、2026-12-31 `09:00-12:00+08` 日历与日配额 10、时长 600s、偏移 `60/60/0/0`、资源与预约策略发布、建 P/Q 任务单 | 全部 `200/201`；回读 `revision=1`；未来开放日与时区核对一致 | `03-run-steps1-5.log` |
| 3 只读试算与候选 | P 发起 `POST /agent-runs`（真实 Python + MQ + Worker），随后 P/Q 各 `POST /exam-orders/{id}/plans` | Agent Run `26bf1bf5-aabe-4cfd-8e7f-02934f928cc3` → `TRIAL_READY`、`READ_ONLY_TRIAL`、`VALID`、`JAVA_SINGLE_TASK`、`trialCandidates=3`；新登录会话读取旧会话 Run 被拒 `403`；P/Q 同获 `2026-12-31T01:01:00Z`–`01:11:00Z`（精确 60s 偏移）；Agent 本身零 Hold/Appointment 写 | `03-run-steps3-5.log` |
| 4 预占、冲突、确认 | P `POST /holds` 首次+重放；Q 抢占同一方案；P `confirm` 首次+重放；查回执/详情/历史 | Hold `201`→重放 `200 (replayed=true)`；Q 抢占 **`409 STALE`**（`stale quota_balance version`）；Q 查 P 的 Hold/Appointment 均 `404`；Confirm `201`→重放 `200 (replayed=true)`；`CREATE_HOLD`/`CONFIRM` 回执均 `200`；预约历史 `items=1`、`CONFIRMED v1` | `04-run-steps4-5.log` |
| 5 通知与观测 | 轮询 `GET /notifications`、P 已读、Q 拒读、A 查 `operations/summary` 与 `events` | 自动站内通知 `20429ac1-3560-45d5-98bd-a450b8ad6e33` 到达并首次已读 `200`；Q `404`；`operations/events` 返回 7 条（PG `operation_observation=121`）；PID 1 `components={redis:UP, rabbitmq:UP, postgres:UP}` | `04-run-steps4-5.log`、`05-ops-summary.json` |
| 6 整服重启与恢复 | 停 PID `31916` → 启新进程 PID **`7076`** 复用同库 → 重登 P → 回查预约/回执/通知 → 重放成功 `CONFIRM` | Flyway `Schema "medslot" is up to date. No migration necessary.`；重启后重放 `CONFIRM` `200` 返回原预约 `5c0eee88-096e-42ed-803e-45d76329cb37`；`appointments=1`、`exam_tasks=1`、`notices=1`、`receipts=2`、3 个 `quota_balance` 桶均保持 `general_held=1, general_used=0, version=2` | `06-restart-verify.log` |

### 独立 PG / RabbitMQ / Redis 终态核查（`05-pg-audit-full.log`、`05-pg-audit-final.log`）

- **业务终态**：`booking_hold` = `CONFIRMED v2`（1 行）、`hold_item` = 1、`appointment` = `CONFIRMED v1`（1 行）、`exam_task` = `SCHEDULED v1`（1 行）、`resource_allocation` = 3、`durable_timer` = 1、`quota_balance` = 3 桶均为 `general_held=1, general_used=0, version=2`（确认未二扣）。
- **真实 MQ 链路（非 PG 兜底）**：
  - `outbox_event`：`AgentRunReady` ×2 (`PUBLISHED`, traced)、`AppointmentConfirmed` ×1 (`PUBLISHED`, traced)、`HoldExpiryDue` ×1 (`PUBLISHED`)；另有 2 条无默认 MQ 消费者的领域事件维持 `PENDING`（`UnitDayPlanChanged`、`HoldCreated`）。
  - `inbox_event`：`agent-run-ready-wakeup-v1` ×2、`patient-notice-v1` ×1（均在发布后 200～780ms 内消费完成）。
  - `notification_job`：`DONE` = 1；`patient_notification`：`APPOINTMENT_CONFIRMED`、`is_read=t`。
  - **队列终态**：`ms.int.20261229_int01.*` 与 `medslot-medslot.incident.queue` 均积压 `0`。
- **服务日志**：`server-pid1.log` 与 `server-pid2.log` 均 **0 WARN / 0 ERROR / 0 Exception**。

---

## 3. 发现的问题与处理（缺陷台账）

| 编号 | 级别 | 分类 | 复现与现象 | 根因与处置 | 状态 |
|---|---|---|---|---|---|
| `INT-01-01` | P2 | 构建/文档 | 按 `backend/README.md` 直接执行 `mvnw -pl medslot-infrastructure exec:java -Dexec.mainClass=...InitializeTenant` 报错 `NoClassDefFoundError: com/medslot/domain/overload/AdmissionAlgorithms` | 本地 Maven 仓库 `medslot-domain-0.0.1-SNAPSHOT.jar` 仍为 D-M10-01 前旧包；先执行 `-pl medslot-infrastructure -am -DskipTests install` 后 4/4 初始化检查全部通过（建议后续补充 README 说明） | 已绕过并记录（待文档同步） |
| `INT-01-02` | P2 | 观测行为 | 服务 PID `7076` 冷重启后尚未触发高成本计算前，`GET /operations/summary` 返回 `components.redis = "DEGRADED"`（`postgres=UP, rabbitmq=UP`） | `HighCostAdmission` 仅在首次高成本请求时懒建立 Lettuce 连接，连接为 `null` 时报 `DEGRADED`；PID 1 经历 `POST /plans` 后为 `UP`。非功能阻断，记录供方案 D 评估是否在启动或健康检查中区分 `IDLE` / `DEGRADED` | 记录待评估（未改源码） |
| 备注（脚本） | - | 联调客户端 | 初次脚本误用非 UUID `Idempotency-Key`（得 `400 INVALID_UUID_HEADER`）、误读 `candidates`/`version`/`CONFIRM_HOLD` | 均系脚本字段名/格式错误，修正后 `run_int01.py` 与 `run_int01_step4_5.py` 全通 | 已修 |

---

## 4. 留给 `D-INT-02` 的可复用数据谱系（非敏感）

完整 JSON 清单见 `backend/.verify-logs/d-int-01/int01-state.json`：

- **DB**：`ms_int_20261229_int01`（`schema=medslot`）
- **租户 A / B**：`c1334291-24f0-47a8-8bcc-ae5fc6f059d3` (`int-hospital-a`) / `e0eca12a-5a12-4d76-9feb-2964f6cbdfc1` (`int-hospital-b`)
- **资源**：科室 `8e2f3790-bd08-4ab5-acc7-301e89b3f51f` (`int-rad`)、技师 `fbe5a6b7-e1cc-41af-bddc-6fb54858b3a8` / 资源 `82f84e2c-d86c-40a9-8025-d114d3039813`、检查室 `7c8206c1-f74c-4ed6-8286-56d897ef2805` (`int-rm1`)、设备 `f033c0f3-51e1-45f3-8182-098e532e64e0` (`int-ct1`)、检查项目 `f1df1d82-e0b4-41ce-a679-903d9af9672c` (`int-ct-chest`)
- **患者与单据**：患者 P `cd6cce9e-b37e-4a57-96ad-c2f3e14fcbc0`（已预约 `5c0eee88-096e-42ed-803e-45d76329cb37`，日 `2026-12-31 09:01-09:11+08`）、患者 Q `5fe0ecc8-ce42-4b0b-9139-ef1d70f77fc9`（任务单 `d4c61396-d9c8-4fc8-8f77-2ce65b49f9f7`，未被预约）
- **停止边界**：本批未修改任何生产源码、历史迁移、方案区或已采纳 ADR；未调用付费模型；未执行 `git commit/push/reset`；未启动 `D-INT-02`。
