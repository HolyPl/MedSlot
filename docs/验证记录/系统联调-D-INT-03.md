# 系统联调验证记录 · D-INT-03 r1「取消、原子改约、候补与通知联动」

- **批次与范围**：`D-INT-03 r1`（[模块11前全系统业务联调方案 r3](../项目设计/模块11前全系统业务联调方案.md) §6；全部 4 组业务场景、11 项取消/原子改约/候补/通知失败处置操作）
- **日期**：2026-12-29
- **复用隔离库与进程**：`ms_int_20261229_int01`（`schema=medslot`，`runTag=20261229_int01`），独立正式 `medslot-server` JAR（PID `14376`，`127.0.0.1:18080`，5 条隔离 MQ 队列，启动时 `/actuator/health=UP` 与 `GET /operations/summary={"redis":"UP","rabbitmq":"UP","postgres":"UP"}`）
- **原始证据目录**：`backend/.verify-logs/d-int-03/`
- **接口覆盖台账**：[系统联调接口覆盖.csv](系统联调接口覆盖.csv)（本批新增 **11 / 11** `PASS`，累计 **`118 / 154`** 个 `/api` 操作 `PASS` + **4** 项非 `/api` 基础设施项 `PASS`，剩余 **36** 项 `NOT_RUN` 归属 `D-INT-04～06`）
- **生产源码变更**：**无（零 P0 / 零 P1 / 零新 P2 缺陷）**。

---

## 1. 四组真实 HTTP 业务联调与独立 PG 审计

### 组 1 · 原子改约、失败保旧与旧通知纠正（`01-g1-g2.log` & `01b-g1-g2-pg-audit.log`）

- **自重叠原子改约与幂等/防篡改**：对患者 P 预约 `26c04666-34d5-4dd7-a331-06e6fd82cdd0`（`v1`，`09:00-09:10+08`）生成 `RESCHEDULE` 预览（`09:05-09:15+08`），提交 `200`、同键重放 `200 (replayed=true)`、同键异载荷 **`409 IDEMPOTENCY_KEY_REUSED`**、篡改 `planDigest` 及陈旧 `expectedVersion` 均 `409`，患者 Q 越权调 `change-plans`/`reschedule`/`cancel` 均 `403/404`。
- **回执与旧通知纠正**：`GET /booking-operations/RESCHEDULE` 返回 `COMMITTED`；`patient_notification` 形成 `topic_seq 1 -> 2` 链路（新 `APPOINTMENT_RESCHEDULED` `f1206499-...` 的 `correction_of = b2004dba-...`，旧通知 `current=false`）。
- **改约失败保旧（`INV-05`）**：生成改约预览后将目标设备置 `UNAVAILABLE`，提交 `reschedule` 返回 `409`；回查原预约仍为 `CONFIRMED v2`（`01:05:00Z`），失败预览停留在 `VERIFIED`（`result_version=NULL`），设备随后按 `RECOVERY_PENDING -> AVAILABLE` 恢复。
- **PG 守恒**：`appointment=CONFIRMED v2`、`appointment_change=APPLIED (1->2)`、`g1_active_alloc=3`、`g1_guards=4`、`stock_balance reserved=1/consumed=0 v2`、`quota_balance general_held=1/general_used=0 v2`。

### 组 2 · 合法取消、净释放触发 `NEW` 候补与接受（`01-g1-g2.log` & `01b-g1-g2-pg-audit.log`）

- **登记与越权**：单容量槽位被 P 占用后，Q 调 `POST /waitlist/entries`（`NEW`）成功 `201` + 同键重放 `200`；`GET /waitlist/entries` 与 `GET /waitlist/entries/{entryId}` 均 `200`，P 读 Q 的登记返回 **`404`**。
- **取消与防重复**：P 执行 `change-plans (CANCEL) -> cancel` 成功 + 重放 `200`、再次取消被拒 **`409`**，收到 `APPOINTMENT_CANCELLED` 通知；`cdd4b6c9-...` 置 `CANCELLED v2`，`g2_cancel_active_alloc=0`。
- **MQ 释放联动与接受**：`ResourcesReleased` 经 `outbox_event (PUBLISHED)` → RabbitMQ → `inbox_event (waitlist-release-consumer)` 唤醒 `WaitlistWorker` 向 Q 签发 `NEW` 邀请 `a6c68d86-...` 及 `WAITLIST_INVITATION` 通知；P 越权 `accept` 返回 `403/404`；Q `accept`（含重放 `200`）原子落成新预约 `73b66937-...`（`g2_accept_active_alloc=3`）。
- **PG 守恒**：`waitlist_entry=FULFILLED v3`、`waitlist_offer=ACCEPTED v2`、`stock_balance reserved=1/consumed=0 v4`、`quota_balance general_held=1/general_used=0 v4`（精确完成预占→释放→邀约预留→确认不二扣）。

### 组 3 · `CHANGE` 差量候补、链式补位与拒绝/过期/退出全分支（`02-g3.log` & `02b-g3-pg-audit.log`）

- 创建两枚独立合成患者 R (`1fdbdd79-...`) 与 S (`41a72a19-...`)，四项分支全部通过（`G3_EXIT=0`）：
  1. **拒绝并 FIFO 递补**：R 拒收邀请 `3f46a8ea-...`（`DECLINED v2`，含同键重放），无重复邀约，S 自动获邀 `603637d1-...` 并成单 `f0ceca1f-...`。
  2. **主动退出（`WITHDRAWN`）**：R 在 `INVITED` 态携 `If-Match` + `Idempotency-Key` 调 `DELETE /waitlist/entries/0449ace7-...`（含同键重放），状态置 `WITHDRAWN v3`，在途邀请撤销并自动递补 S（`b1e97ae6-...` → `a84dd0c1-...`）。
  3. **`CHANGE` 差量候补与链式补位**：R 持晚时段（`09:20-09:30`）登记 `CHANGE`（`EARLIER`）等待早时段，S 等晚时段。P 取消早时段后，R 获 `CHANGE` 邀请（接受前原晚时段预约完整保留），R 接受后原子换至 `09:00`（`0733ab2e-...`，`CONFIRMED v2`，旧通知追加纠正），净释放的晚时段链式递补 S（`6a831cc1-...` → `57b94c93-...`）。
  4. **自然超时回收与防复活（30s TTL）**：邀请 `76c584c8-...` 到期后真实转为 `EXPIRED v2`，收到 `WAITLIST_OFFER_EXPIRED` 通知，再调 `accept` 被拒 **`409`**，槽位随后被 S 合法重订（`f17ecb15-...`）。
- **说明**：首轮 `02-g3.log` 前 3 场景及过期防复活均已通过，仅末步 S 重订触发 **`409 LIMIT_EXCEEDED: patient active hold/offer limit reached (2/2)`**（真实命中防囤积限制）；修正脚本让 S 接受前两张递补单释放额后全绿。
- **PG 终态审计（`PG_AUDIT_G3_EXIT=0`）**：`active_delta_stock=0`、`active_delta_quota=0`、`active_waitlist_delta_guards=0`、`leaked_pending_offers=0`；`CHANGE` 耗材 `reserved=2/consumed=0 v5`、`EXPIRY` 耗材 `reserved=1/consumed=0 v6`，对应 `quota_balance` 完全相等。

### 组 4 · 可靠消息去重与 ADMIN 通知失败单次安全重试（`03-g4-auth.log`、`03-g4-dead-mq.log`、`03b-g4-amqp-dedup.log`）

- **鉴权与负例矩阵**：`GET /notification-jobs` 对 PATIENT / 跨租户 `403`、非法 `state`/`cursor` `400`、`state=DONE` 正常键集分页（`page1=2, page2=2`）；`POST .../retry` 对 `DONE` / 错 `expectedFence` 返回 `409`、不存在 `jobRef` `404`、PATIENT `403`。
- **真实 `DEAD -> retry -> DONE`**：
  - 在独立 `psql` 会话对 `medslot.patient_notification` 持有短暂 `EXCLUSIVE` 表锁后确认预约 `6164a2c8-...`；轮询取消被阻塞的 `SELECT ... FOR UPDATE` 查询（**3 次真实取消**：`16:10:43.563` → `16:10:46.418`（≈2s 退避）→ `16:10:57.574`（≈10s 退避）），驱动 `PatientNoticeWorker` 真实耗尽有限重试落为 **`DEAD | attempts=3 | TRANSIENT_FAILURE | fence=3`**（随后 `ROLLBACK` 释放表锁）。
  - ADMIN 查询 `GET /notification-jobs?state=DEAD` 确认 `canRetry=true` → 调 `POST /notification-jobs/1301dc3a-.../retry` 返回 **`202`**（同键重放 **`200 replayed=true`**，`fence 3->4`，`decision=REQUEUED`）→ 后台真实送达通知 `a0aef733-...`（终态 `DONE | attempts=1 | fence=5 | DELIVERED`）→ `notification_retry_receipt` 不可变落库 → 换新键二次 retry 或传旧 fence 均拒 **`409`**。
- **AMQP 重复投递去重**：通过 `PublishDup`（`amqp-client 5.25.0`）向 `ms.int.20261229_int01.notice.exchange`（routing key `notice`）真实重复投递 3 份已处理信封，队列排空至 `0`，实测 **`inbox=1->1`、`notif=1->1`**，零重复通知；4 条 `running` AMQP 连接在线。
- **全局统计（零报错）**：Tenant A `notification_job` 为 **`DONE=59, SUPPRESSED=17, DEAD=0`**；`inbox_event` 为 `patient-notice-v1=76`、`waitlist-release-consumer=23`、`app-expiry-worker=32`、`agent-run-ready-wakeup-v1=2`。

---

## 2. 边界说明与可复用谱系

- **已知非阻断边界**：`outbox_event` 中 `WaitlistChangeOfferExpiryDue (PENDING=2)` 属 `CHANGE` 候补到期由 PG `durable_timer`/扫描驱动而非 MQ 消费的既定实现；`HoldCreated (PENDING=39)` 与 `UnitDayPlanChanged (PENDING=68)` 属 ADR-003 默认未启投影消费的既定边界。本批 `PatientNoticeWorker` 的 PG 扫描周期（2s）与 MQ 轮询通道（500ms）共同在线运行；未另行人为停 Broker 采集独立 PG 兜底计数。
- **可复用数据谱系**：完整非敏感 ID 清单见 `backend/.verify-logs/d-int-03/int03-state.json`。
- **清理与边界**：自启 Java 进程（PID `14376`）已停止，端口 `18080` 已清空；保留 PG/Redis/MQ 共享容器与 `ms_int_20261229_int01`。未修改任何生产源码、迁移、方案区或已采纳 ADR，未执行 `D-INT-04～06`、模块 11 或 Git 提交/推送/重置。