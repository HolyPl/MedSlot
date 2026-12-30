# 系统联调验证记录 · D-INT-05 r1「AI Agent 协商、偏好与显式授权交易」

- **日期**：2026-12-29
- **批次**：`D-INT-05 r1`（基于隔离库 `ms_int_20261229_int01`、`schema=medslot`、Flyway V1～V62 与 `int04-state.json`）
- **环境**：独立启动正式 `medslot-server` JAR（`127.0.0.1:18080`，`identity,dev-openapi`，9 开关全 `true`，5 条隔离 MQ 队列 `ms.int.20261229_int01.*`，本地 Python `agent/.venv` 确定性提取器；**零 DeepSeek/付费模型调用**）。
- **重启证明**：真实 OS 进程重启 **`PID 1 = 11612` → `PID 2 = 21040`**（均已干净停止，端口 `18080` 无监听；保留 PG/Redis/MQ 容器及隔离库）。
- **源码改动**：**无**（`0` P0 / `0` P1 / `0` 新 P2；零迁移、零新权限、零新路由）。
- **累计接口覆盖**：原位更新 [系统联调接口覆盖.csv](系统联调接口覆盖.csv) — 本批 **13/13 `PASS`**，累计 **`154/154`** `/api` 操作全覆盖（`0` `/api` `NOT_RUN`），总行 `159`（`PASS=158`，仅 `D-INT-06 UI/Frontend` 记 `NOT_RUN`）。

## 1. 四组场景实测结果与核心断言

| 组 | 覆盖操作 / 场景 | 关键实证 | 证据日志 |
|---|---|---|---|
| **组 1** 长期时段偏好、排序与撤销 | `GET/PUT/DELETE /preferences/time-of-day` | 初始 `UNSET v0 ETag="0"`；`ADMIN`/租户 B `403`、raw `true`/非法枚举/`consent=false` `400`、旧 `expectedVersion` `409`、旧 `If-Match` `409/412`；保存 `AFTERNOON v1` 后中性试算（唯一纯汉字设备名 `专属仪{甲..癸}`）`preferenceHint.orderedCandidateAliases=['cand-2','cand-3','cand-1']`（`14:00`/`14:30`/`09:00`）；当前轮硬约束 `"必须在2027-01-0410点前完成"` 覆盖历史偏好（`hintAliases=[]`，仅返回 `09:00`）；`REVOKE` 后 `state=REVOKED v=2 value=NULL` 且无同意主体，**重启后（PID 2）仍保持 `REVOKED`，墓碑未复活**。 | `01-g1-g2.log`, `01b-g1-g2-pg-audit.log`, `02b-restart-recover.log` |
| **组 2** 多轮只读协商、SSE、控制与注入防护 | `POST .../turns`, `POST .../decisions`, `POST .../controls`, `GET .../events` | 冲突请求进入 `WAITING_USER v=3`；SSE 首连快照 `/3`，带 `Last-Event-ID: .../1` 续传精准补发 `['/2','/3']`（零重复）；先 `REJECT` 保旧 `WAITING_USER v=4` 并推送增量 SSE `/4`；多轮放宽+显式 `ACCEPT` 后达 `TRIAL_READY cands=1`；控制链 `PAUSE -> SUSPENDED -> RESUME -> RUNNING -> CANCEL -> CANCELLED`，终态 SSE `200`（1 帧）后带 `Last-Event-ID` 重连返回 **`204`**；Prompt 注入请求（要求删除检查/改医院规则/替他人预约）被拦截于 `WAITING_USER / CLARIFY_REQUIRED`，零正式写入；同患者新登录令牌与他患者 Q5 访问旧会话 `runId` 全部 `403/404`。 | `01-g1-g2.log`, `01b-g1-g2-pg-audit.log` |
| **组 3** 本人新单两步授权、隔离与重启回执恢复 | `POST /agent-executions/bookings`, `GET .../{id}`, `POST .../challenges`, `decisions`, `controls` | 从 `TRIAL_READY` 准备 `exec=24527811-...`（`s1=201`、`s2=201` 重放、`opts=3`、`WAIT_HOLD_AUTH`）；确认 `OptionView.optionId`（`f1e3777f-...`）为 PG 真实 `schedule_plan.id (purpose='AGENT')`，普通 `POST /holds` 拒收（`400 INVALID_INPUT`）；新登录/他患者访问 `403/404`；两步授权 `CREATE_HOLD`（错 `viewDigest` `409`、重放 `200`、异载荷 `409` → `HELD v=3`）→ `CONFIRM`（`BOOKED v=5`）；普通 `GET /appointments/{id}` 与带真实 `operation_receipt.idempotency_key` 的 `GET /booking-operations/CONFIRM` 交叉核验一致；`F13-10` 调 `STOP` 后原预约仍 `CONFIRMED`；第三方抢占单容量槽位后旧挑战被拒 `409`（PG 证实 `active_hold_id=NULL` 零泄漏）；**重启 PID 1→PID 2 后** `GET` 与 `controls (RECOVER)` 仍 `200 BOOKED/CONFIRMED`，`operation_receipt` 为 `CREATE_HOLD=1 / CONFIRM=1`（**`dupCommits=0`**）。 | `02-g3-g4.log`, `02b-restart-recover.log`, `02c-g3-g4-pg-audit.log` |
| **组 4** Agent 改约/取消显式授权与全表守恒 | `POST /agent-executions/changes` + `challenges/decisions` | 对 2 项预约发起歧义部分取消 `"帮我取消其中一项检查"` 安全进入 `NEEDS_CLARIFICATION`（原预约保持 `CONFIRMED v=1`）；明确 `targetTaskIds` 改约先 `REJECT`（零修改保持 `v=1`），再 `ACCEPT` 原子升级 `v=2`（`newStart=2027-01-02T01:20:00Z`）；显式 `ACCEPT` 取消升至 `CANCELLED v=3`。PG 证实：`appointment_change` 留痕 `RESCHEDULE APPLIED v1->v2` 与 `CANCEL APPLIED v2->v3`（均 `via_agent=t`）；`patient_notification` 依次 `CONFIRMED (f) -> RESCHEDULED (t) -> CANCELLED (t)` 完整纠正链；`cancelled_active_allocs=0`；耗材 `stock_balance` 仅剩 2 项在约预约占用（`reserved=2, consumed=0, v=4`），取消项全释。 | `02-g3-g4.log`, `02c-g3-g4-pg-audit.log` |

## 2. 数据库审计摘要（零 SQL 错误）

- `01b-g1-g2-pg-audit.log`（`G1G2_PG_EXIT=0`）：
  - `patient_booking_preference`：`REVOKED | version=2 | value=NULL | had_consent=f | has_consent_principal=f`。
  - 5 个只读 Run 的 `agent_checkpoint` 与 `agent_run_event` 计数与 `run_version` 一致（`10/10`、`3/3`、`3/3`、`2/2`、`4/4`）；`ro_appts_for_p5 = 0`。
- `02c-g3-g4-pg-audit.log`（`G3G4_PG_EXIT=0`）：
  - 新单预约 `154b134b-...`：`CONFIRMED v1`、`exam_task SCHEDULED v1`、3 条有效 `resource_allocation`、4 条 `booking_span_guard`（1 `PATIENT` + 3 `UNIT`）、`stock_balance reserved=1 consumed=0 v=2`、`operation_receipt` `CREATE_HOLD=1 / CONFIRM=1`。
  - 抢占竞争 Run `776eb46a-...`：`phase=WAITING_TOOL | booking_stage=HOLD_INTENT | active_hold_id=NULL | booked_appointment_id=NULL`；胜方 Q 预约 `c1ebe3da-...` `CONFIRMED v1`。
  - 变更预约 `c6482e1e-...`：`CANCELLED v3`，`cancelled_active_allocs=0`，`patient_notification` 3 条含 2 条 `correction_of=t`。
  - `agent_execution_challenge`：6 条完整状态记录（`CREATE_HOLD ACCEPTED`、`CONFIRM ACCEPTED`、`RESCHEDULE REJECTED`、`RESCHEDULE ACCEPTED`、`CANCEL ACCEPTED` 及竞争尝试记录）。

## 3. 遗留与边界说明

- **脚本联调修正（非生产缺陷）**：联调初期因复用库内历史同名设备 `"智能设备"` 及 `cccdd3` 子串命中旧设备别名导致提取器合并多设备 `REQUIRED_EQUIPMENT`，已改为唯一纯汉字设备名 `专属仪{甲..癸}`；`GET /booking-operations/CONFIRM` 需携带真实 `Idempotency-Key`；非终态 SSE 需有界行读取；`POST /agent-executions/changes` 改约需传显式 `targetTaskIds` 与周几/相对日期。以上均属联调脚本或契约用法核对，生产实现零缺陷。
- **未执行范围**：未调用 DeepSeek/付费模型；未执行 `D-INT-06`（安全降级与系统收尾）与模块 11 压测；无 Vue 前端工程（`UI/Frontend` 维持 `NOT_RUN` 交 C）。
- **原始证据目录**：`backend/.verify-logs/d-int-05/`（`01-g1-g2.log`, `01b-g1-g2-pg-audit.log`, `02-g3-g4.log`, `02b-restart-recover.log`, `02c-g3-g4-pg-audit.log`, `int05-state.json`, `server-int05-p1.log`, `server-int05-p2.log`）。
