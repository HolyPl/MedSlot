# 系统联调验证记录 · D-INT-02 r1「资源配置、组合求解与预约交易」

- **批次与范围**：`D-INT-02 r1`（[模块11前全系统业务联调方案 r2](../项目设计/模块11前全系统业务联调方案.md) §5；含 `D-INT-01` 审查合并的阶段 A 两项 P2 源码小整改、文档补充与四项补验，及阶段 B 全部 5 组 64 项接口覆盖）
- **日期**：2026-12-29
- **复用隔离库**：`ms_int_20261229_int01`（`schema=medslot`，`runTag=20261229_int01`，沿用 `D-INT-01` 租户 A/B 与历史数据）
- **原始证据目录**：`backend/.verify-logs/d-int-02/`
- **接口覆盖台账**：[系统联调接口覆盖.csv](系统联调接口覆盖.csv)（本批新增 **64 / 64** `PASS`，累计 **`107 / 154`** 个 `/api` 操作 `PASS` + **4** 项非 `/api` 基础设施项 `PASS`，剩余 **47** 项 `NOT_RUN` 归属 `D-INT-03～06`）

---

## 1. 阶段 A · `D-INT-01` 缺陷整改与四项漏项补验

### 1.1 代码与文档最小修改

- **`INT-01-02`（`HighCostAdmission.java`）**：更新 `redisStatus()`：当 `client == null` 返回 `"NOT_CONFIGURED"`、`closed.get()` 返回 `"DEGRADED"`；当当前连接为 `null` 时调用既有 `connected()`（复用 CAS 单胜者、50ms 连接超时及失败后 1s 退避，不改变 Lua 双桶与退避语义），再按 `c != null && c.isOpen()` 返回 `"UP"` / `"DEGRADED"`。
- **`INT-01-03`（`IncidentConfiguration.java`）**：`incidentMqPipeline(...)` 新增 `@Value("${medslot.incident.mq-namespace:}") String mqNamespace`，非空优先、为空回退 `"medslot-" + schema`；同步更新 `Start-IntServer.ps1` 传入 `--medslot.incident.mq-namespace=ms.int.${RunTag}.inc`，使 5 条联调队列全部按 `runTag` 隔离。
- **`INT-01-01`（`backend/README.md`）**：在 `InitializeTenant` 命令旁补充：`medslot-domain` 变更或 `.m2` 快照过期时先执行 `-pl medslot-infrastructure -am -DskipTests install` 再运行 `exec:java`。

### 1.2 定向回归与构建

- `01-phaseA-targeted-it.log`（`PHASE_A_IT_EXIT=0`）：
  - `medslot-domain` **135/135**、`medslot-infrastructure` **7/7**、`medslot-server` 单测 **7/7**；
  - `AppDrivenIncidentWorkerIT` **1/1 PASS**；
  - `TenantObservation02E2EIT` **4/4 PASS**；
  - `RedisReconnect02IT` **2/2 PASS**。
- `02-build.log`（`BUILD_INSTALL_EXIT=0`）：重新安装 `medslot-domain`、`medslot-infrastructure`、`medslot-solver`、`medslot-server` 最新 JAR。

### 1.3 四项补验实证（`03-phaseA-gaps.log`、`03b-gap3-gap4.log`、`03c-amqp-and-missing-cfg.log`）

| 补验项 | 实际结果 |
|---|---|
| 冷启动未发高成本请求前查 `GET /operations/summary` | **`GAP1_COLD_START_COMPONENTS: {"redis": "UP", "rabbitmq": "UP", "postgres": "UP"}`**（`INT-01-02` 闭环） |
| 零报错 PG 终态 SQL 核查 | `PG_SQL_EXIT=0`：`booking_span_guard`（`HOLD_ITEM=1`, `RESOURCE_ALLOCATION=3`）、`resource_allocation(EQUIPMENT/ROOM/STAFF, active=t)`、`durable_timer(hold-expire:3faf6aaa-..., FIRED, fired=t)`、`operation_receipt(CREATE_HOLD/CONFIRM)`、`outbox_event` 按类型分列（`PUBLISHED`: `AgentRunReady×2`/`AppointmentConfirmed×1`/`HoldExpiryDue×1`；`PENDING`: `HoldCreated×1`/`UnitDayPlanChanged×1`，属 ADR-003 默认未启用投影消费的已知架构边界） |
| 在线 MQ 拓扑/连接与即时 Redis 键/PTTL | 5 条隔离队列全部就绪（含 `ms.int.20261229_int01.inc.incident.queue`，`INT-01-03` 闭环），`rabbitmqctl list_connections` 显示 **4 条 `running` AMQP 连接**（注：各 Worker 采用拉式 `basicGet` 轮询而非推式 `basicConsume`，故 `consumers` 列显示 `0`，但实际消息发布/消费已由 `inbox_event` 与 `notification_job DONE` 实证）；调用 `POST /plans` 后 3s 内即时抓获 Redis 双桶：`ms:int:20261229_int01:f19:{...}:compute` (`PTTL=4474ms`) 与 `...:BOOKING_PLAN` (`PTTL=4318ms`) |
| 历史 `CREATE_HOLD` 重放与缺关键配置拒算 | `GAP4_CREATE_HOLD_REPLAY_OK: status=200 holdId=3faf6aaa-915a-466b-b5fd-882892d818e0 replayed=True`；缺日历/配额日期 `2027-01-08` 调 `POST /plans` 返回 `HTTP=200 STATUS=INFEASIBLE_IN_CANDIDATE_DOMAIN PLANS=0`（不把缺失当空闲） |

---

## 2. 阶段 B · 全量 64 项接口覆盖与关键实证

### 组 1 & 组 2（63 项，`04-g1-g2.log`，`G1_G2_EXIT=0`）

- **组 1（24 项，身份/科室/账号/人员/患者）**：全部 `PASS`。关键反例均验：陈旧 `expectedVersion` → `409`；跨租户/非 ADMIN → `403`；**最后有效 ADMIN 保护**（停用或降权唯一 ADMIN → `409`）；停用技师后旧令牌 `401` 且 `GET .../resource` 确返回 **`assignable: false`**（后已恢复）；`EXAM_STAFF` 可读本人档案与所属科室 `200`，越权读列表/同事/患者均 `403`；患者改密错原密码 `401`、新旧相同 `400`、成功 `204` 后旧令牌 `401` 且新密码重登 `200`（后恢复原密码）。
- **组 2（39 项，资源/耗材/规则/DAG/安全/诊断/刷新）**：全部 `PASS`。关键反例均验：创建正库存耗材（`initialQuantity=2`）；`DAG` 循环依赖提交拒绝 `400/409`；**维护窗口 `09:00-10:00+08` 真实排斥候选**（`earliestStart=2027-01-01T02:01:00Z >= 2027-01-01T02:00:00Z`）；设备置 `UNAVAILABLE` 阻断旧 Plan `POST /holds` 返回 `409`（后经 `RECOVERY_PENDING -> AVAILABLE` 恢复）；`POST /resource-search` 诊断查询 ADMIN `200` / PATIENT `403`；发布新规则后 `rule-refresh` 递增 `revision=2`，旧修订号 `1` 调 `POST /plans` 返回 `409`。

### 组 3 & 组 4（1 项新 SSE + 组合/竞态/耗尽/防篡改/自然过期，`05-g3-g4.log` & `05b-g3-g4-pg-audit.log`）

- **跨日 DAG 与 `sameDayRequired` / `allowCrossDay`**：`sameDayRequired=true` → `INFEASIBLE_IN_CANDIDATE_DOMAIN`；`allowCrossDay=true` → `FEASIBLE`（`gapSec=82800.0`，`tA_end=2027-01-02T02:00:00Z`, `tB_start=2027-01-03T01:00:00Z`）。
- **排程进度 SSE（`GET .../plan-progress/{progressId}/events`）**：携 `X-Progress-Id` 真实收到 SSE 帧（`id:BOOKING/3e2e4ad3-19cf-4b10-8975-7c3c50f1ffb0/3`）、`Last-Event-ID` 重连返回 **`204`** 终态追平、患者 Q 越权读 P 的进度被拒 **`404`**。
- **双人线程屏障并发争抢**：`threading.Barrier(2)` 同时争抢同一单容量资源+最后 1 份耗材 → **`[('Q', 201), ('P', 409)]`**；胜方同键重试 `200 (replayed=true)`；耗材耗尽（2/2 占用）后第 3 单 `POST /plans` → `INFEASIBLE_IN_CANDIDATE_DOMAIN`。
- **幂等防篡改**：同 `Idempotency-Key` 换不同载荷（`holds`/`confirm`）→ `409`；篡改 `planDigest` 或陈旧 `expectedHoldVersion` → `409`。
- **自然 120s Hold 过期与确认双向保护（`INV-04`）**：胜方未确认 Hold `68a94a5b-03d3-4379-9d5e-c6e87e2950ad` 到期后真实自动回收，再调 `confirm` → `409` 拒绝不可复活；既有已确认 Hold 不受影响。
- **独立 PG 终态核查（`G34_PG_AUDIT_EXIT=0`）**：
  - `booking_hold`：G3 与 `D-INT-01` 保持 `CONFIRMED v2`，G4 到期单为 **`EXPIRED v2`**；
  - `durable_timer`：`hold-expire:68a94a5b-...` = **`FIRED` (`fired=t`)**；
  - `resource_allocation`：过期单 3 条全部 **`active=f`**；
  - `booking_span_guard`：`expired_active_guards = 0`（全局 `HOLD_ITEM=3`, `RESOURCE_ALLOCATION=9`）；
  - `stock_balance`（`9b54dd99-...`, `initial=2`）：**`reserved=1, consumed=0, version=4`**（G4 过期退回 1 份，G3 保留 1 份）；
  - `exam_task`（G3 预约 `b71385d6-52f0-4082-8770-bae8988dad88`）：两项均为 `SCHEDULED`，时段分别为 `2027-01-02 01:50-02:00Z` 与 `2027-01-03 01:00-01:10Z`；
  - `quota_balance`：54 桶 `sum_held=10, sum_used=0` 精确守恒。

### 组 5（Linux Docker 真实 OR-Tools 9.15 CP-SAT，`06-g5-cpsat.log`、`06b-g5-pg-audit.log`、`06c-g5-timeout.log`）

- 在 `maven:3.9.9-eclipse-temurin-21` Linux Docker 容器内（`127.0.0.1:18082`，`MEDSLOT_SOLVER_CLASSPATH` 挂载 `medslot-solver-0.0.1-SNAPSHOT.jar` + `ortools-linux-x86-64-9.15.6755.jar`）运行同一正式 `medslot-server` JAR，直连 `ms_int_20261229_int01` / Redis `16379` / MQ `45672`（Windows 原生未做任何 OR-Tools 排障）。
- **首次观察（默认 5s 预算）**：3 窗 × 3 组合 × 5 项紧耗材单触发 `CPSAT` 冷启子进程超过 5s，返回 `status=UNKNOWN, solverPath=BUDGET_EXHAUSTED, degraded=true`（绝不误报无解）。
- **15s 预算完整求解与 Rank #2 确认**：
  - `G5_CPSAT_SOLVE: {"status": "FEASIBLE", "solverPath": "CPSAT", "planCount": 3, "degraded": false}`（`AUTO` 路由直达真实 **`CPSAT`**）；
  - 显式选择 **第 2 名（Rank #2，`planId=6c3da8ec-591d-4739-ae04-0c48a96ab8dc`）** 完成 `holds -> confirm`，生成预约 **`4a3bb545-12dd-4a9a-adca-8d9ac1b74b58`**；
  - 独立 PG 核查（`G5_PG_AUDIT_EXIT=0`）：`appointment=CONFIRMED v1`、**5 项 `exam_task`** 均为 `SCHEDULED`（`00:00-00:10Z`、`00:11-00:21Z` 精确 60s DAG 间隔、`01:10-01:20Z`、`02:20-02:30Z`、`03:00-03:10Z`）、**`g5_allocs=15`**、**`g5_guards=20`**、**`stock_balance reserved=5/consumed=0`**。
- **区分 `UNKNOWN` 与 `PROVEN_INFEASIBLE`**：
  - 真无解窗口（5 分钟窗口无法容纳 5×10 分钟 DAG）：`G5_TRUE_INFEASIBLE: {"status": "INFEASIBLE_IN_CANDIDATE_DOMAIN", "planCount": 0}`；
  - 一次性 `--medslot.booking.solve-budget-ms=1` 容器探针（`127.0.0.1:18083`，测毕立即清理）：`G5_TIMEOUT_PROBE: {"http": 200, "status": "UNKNOWN", "solverPath": "BUDGET_EXHAUSTED"}`，`TIMEOUT_PROBE_EXIT=0`。

---

## 3. 留给 `D-INT-03` 的可复用数据谱系（非敏感）

完整清单见 `backend/.verify-logs/d-int-02/int02-state.json`：

- **既有与新增预约**：
  - `D-INT-01` 预约：`5c0eee88-096e-42ed-803e-45d76329cb37`（`2026-12-31 09:01-09:11+08`）
  - 组 3 跨日 DAG+耗材预约：`b71385d6-52f0-4082-8770-bae8988dad88`（`2027-01-02`/`2027-01-03`）
  - 组 5 Linux CP-SAT 5 项 Rank #2 预约：`4a3bb545-12dd-4a9a-adca-8d9ac1b74b58`（`2027-01-04`）
- **新增待处置状态/边界**：组 4 过期 Hold `68a94a5b-03d3-4379-9d5e-c6e87e2950ad`（`EXPIRED`）；耗材 ID 见 `int02-state.json`。
- **已知非阻断边界**：各 Worker 使用拉式 `basicGet` 轮询（RabbitMQ 面板显示 `consumers=0`，实测 4 条 `running` AMQP 连接与 `inbox_event` 消费）；`UnitDayPlanChanged`/`HoldCreated` 默认无消费保持 `PENDING`。
- **本批零新增 P0/P1 缺陷**，全部临时 Java 与 Linux Docker 容器已停止清理（保留基础 PG/Redis/MQ 容器与 `ms_int_20261229_int01`）；未执行 `D-INT-03～06`、模块 11 或 Git 提交/推送/重置。
