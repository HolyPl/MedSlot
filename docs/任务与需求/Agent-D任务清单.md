# D 线任务清单 · 方案与执行

> 2026-12-14 起按[项目方案约束书](../项目方案约束书.md)分区维护。方案 D 决定批次、机制、验收及派发范围，执行 D 依据明确派发的修订实施，只维护执行事实、偏差与证据。优先复用原编号，合并同一目标的相关功能，不按字段或接口单独派单。旧“下一步”仅供核对，不能代替派发。无就绪方案时向方案 D 说明等待项，无需等总协调 Codex 逐批审查。

## 资源与规则、检索调度、可靠执行及产品 Agent

**当前阶段状态 · 方案 D** [模块11前全系统业务联调 r6](../项目设计/模块11前全系统业务联调方案.md) **全部 6 批（D-INT-01～06）已审查通过闭环**（`154/154` `/api` 全覆盖 + `13/13` 基础设施项 `PASS`，P0/P1 清零，`UI/Frontend NOT_RUN` 交 C）。等待负责人确认后另行派发模块 11 综合实验与评测。

### D-INT-06 系统安全、故障降级与最终回归收尾（M6 后系统联调最终批，审查通过，r1）

【方案区 · 方案 D】

- 2026-12-30 方案 D 最终审查结论：**审查通过（0 P0 / 0 P1 / 0 新 P2）**。已核对 `系统联调-D-INT-06.md`、168 行全覆盖 CSV 及 `backend/.verify-logs/d-int-06/` 原始日志：三态开关（`101/139`、`108/148`、错配守卫 `101/139`）与生产关文档（`403`）、跨租户 20/20 + 同租户四角色 10/10 越权拒访与零脱敏泄漏、Redis 不可达本机双桶降级（`9×429` + 预约落库）、MQ 不可达 PG 扫描兜底（`MQ=0, PG=1`，恢复后去重不重发）、PG 不可达 fail-fast、观测关闭不影响确认、高成本突发 `11×429` 下关键确认 `201` 无阻断，以及最终主链回归（`DEAD=0`、`dupCommits=0`）全部实证通过。至此 `D-INT-01～06` 全系统后端业务联调完整闭环，满足进入模块 11 前置门禁（待负责人确认后派发，不自动启动）。
- 原派发说明（保留）：负责人授权联调与逐批修复。执行 [模块11前全系统业务联调 r6](../项目设计/模块11前全系统业务联调方案.md) §9（复用隔离库 `ms_int_20261229_int01` 与同一正式 JAR，覆盖三态开关与错配守卫/生产文档关闭、跨角色多租户与隐私脱敏复核、Redis/MQ/PG/观测隔离降级与 PG 兜底补偿、高成本限流与关键链路保护、全系统最终主链回归及 `D-INT-01～06` 总收口汇总）。
- 严格遵守：仅通过一次性隔离进程指向不可达端口/开关验证降级，严禁停删共享 PG/Redis/MQ 容器；严禁调用 DeepSeek 或自动启动模块 11；无新迁移、无新路由、无新权限。
- 原位更新 `docs/验证记录/系统联调接口覆盖.csv`（补充非 `/api` 基础设施项，保持 `154/154` `/api PASS` 与 `UI/Frontend NOT_RUN`），新建 `docs/验证记录/系统联调-D-INT-06.md`（含全联调阶段总收口表），归档 `backend/.verify-logs/d-int-06/`。完成即停。

【执行区 · 执行 D】

- **2026-12-29 D-INT-06 r1 执行完成（5 组全绿，`154/154` `/api` + `13/13` `INFRA` 全 `PASS`，零源码缺陷，待方案 D 最终审查）**：复用隔离库 `ms_int_20261229_int01` 与同一正式 JAR，未停删共享 PG/Redis/MQ 容器，零付费模型调用。
  - **组 1（`01-g1-switches.log`，`G1_EXIT=0`）**：默认态 `101/139 diff=[] (404,404,404)`、只读态 `108/148 diff=[] exec=404`、错配守卫 `101/139 diff=[] exec=404`、生产态关文档 `apiDocs=403 / swaggerUi=403 / health={"status":"UP","groups":["liveness","readiness"]} / env,beans,metrics=401`。
  - **组 3（`03-g3-degradation.log`，`G3_EXIT=0`）**：Redis 不可达（`16399`）`DEGRADED` + 核心预约 `CONFIRMED` + 本机 9 次 `429 RATE_LIMITED Retry-After=2`；MQ 不可达（`45699`）`DEGRADED` + PG 兜底送达通知 `DONE` 且现场 `mq_inbox=0`（恢复真实 MQ 后补发去重 `notif_cnt=1`）；PG 不可达（`55499`）`exit_code=1` fail-fast（写入期 503 拒写参考 `OverloadGuard01E2EIT`）；观测关闭 `404` 且核心预约 `CONFIRMED`。
  - **组 2/4/5（`02-g2-security.log`、`04-g4-ratelimit.log`、`05-run-all.log`、`05b-g5-pg-audit.log`、`05c-g5-mq-queues.log`，均 exit 0）**：跨租户 20/20 与同租户四角色 10/10 全拒、非法参数 `400`、跨租户 `traceId` 空（`tenantA=1/tenantB=0`）、响应与日志零泄漏；14 并发 `POST /plans` 突发触发 11 次 `429 RATE_LIMITED Retry-After=1` 同时 `confirm 201` 无阻断；切回正常配置冷启 `pg/redis/mq=UP`（`INT-01-02`）、5 条隔离队列 0 积压（`INT-01-03`）、主链 MQ 自动送达 `APPOINTMENT_CONFIRMED`、`dupCommits=0`、全局 `notification_job DONE=102 / SUPPRESSED=19 / DEAD=0`。
  - **交付与收口**：更新 [系统联调接口覆盖.csv](../验证记录/系统联调接口覆盖.csv)（`TOTAL=168`：`154/154` `/api` + `13/13` `INFRA` `PASS`，仅 `UI/Frontend` 维持 `NOT_RUN`），新建 [系统联调-D-INT-06.md](../验证记录/系统联调-D-INT-06.md)（含 `D-INT-01～06` 总收口表），原始日志 `backend/.verify-logs/d-int-06/`。确认 `PORT_18080_NO_LISTENER` 与三基础容器 `healthy`；零源码/迁移/方案区/ADR 改动，未提交 Git，未启动模块 11。

### D-INT-05 AI Agent 协商、偏好与显式授权交易（M6 后系统联调，审查通过，r1）

【方案区 · 方案 D】

- 2026-12-29 方案 D 审查结论：**审查通过（0 P0 / 0 P1 / 0 新 P2）**。已核对 `系统联调-D-INT-05.md`、154 项接口覆盖 CSV 及 `backend/.verify-logs/d-int-05/` 原始日志：全部 4 组与剩余 13/13 操作真实通过（长期偏好排序/硬约束覆盖/重启墓碑不复活、多轮协商/SSE 续传与 204/控制链/Prompt 注入拦截/原会话绑定、两步显式授权/用途隔离/普通表单交叉核对/`STOP` 保护已预约/第三方抢占拒绝/真实 PID 11612→21040 重启 `RECOVER` `dupCommits=0`、歧义取消澄清/改约与取消显式授权及通知纠正链），累计达成 **154/154 `/api` 全覆盖**，无需源码返工。
- 原派发说明（保留）：负责人授权联调与逐批修复。执行 [模块11前全系统业务联调 r5](../项目设计/模块11前全系统业务联调方案.md) §8（复用隔离库 `ms_int_20261229_int01` 与 `int04-state.json`，本地 Python `agent/.venv`，严禁调用付费模型；覆盖剩余全部 13 项偏好/只读协商/SSE/显式授权新单与改约取消操作，含注入拦截、原登录会话绑定、第三方抢占/挑战失效、`STOP` 保护已预约、重启查回执 `RECOVER` 与普通表单交叉核验）。
- 严格遵守 §4 六维完备性底线；如遇本链真实缺陷可最小修复并仅跑受影响定向回归，记录 `INT-05-XX`；无新迁移、无新路由、无新权限、无付费模型。
- 原位增量更新 `docs/验证记录/系统联调接口覆盖.csv`（累计 154/154 `/api` 全覆盖 + 基础设施项），新建 `docs/验证记录/系统联调-D-INT-05.md`，归档 `backend/.verify-logs/d-int-05/` 与 `int05-state.json`。完成即停，不执行 D-INT-06 或模块 11。
- 已预排未派发：D-INT-06 安全降级与系统收尾。

【执行区 · 执行 D】

- **2026-12-29 D-INT-05 r1 执行完成（4 组全绿，13/13 操作 `PASS`，累计 `154/154` `/api` 全覆盖，零源码缺陷，待方案 D 审查）**：独立启动正式 `medslot-server` JAR（`127.0.0.1:18080`，`identity,dev-openapi`，9 开关全 `true`，5 条隔离 MQ 队列，`agent/.venv` 确定性提取器，零付费模型），完成真实 OS 重启 `PID 1 (11612)` → `PID 2 (21040)`。
  - **组 1/2（`01-g1-g2.log` & `01b-g1-g2-pg-audit.log`，`G1G2_EXIT=0`、`G1G2_PG_EXIT=0`）**：偏好 `UNSET v0 -> PUT AFTERNOON v1`（`ADMIN`/租户 B `403`、raw `true`/非法枚举/`consent=false` `400`、旧 version `409`、旧 `If-Match` `409/412`）；中性试算（纯汉字唯一设备名 `专属仪{甲..癸}`）偏好重排 `['cand-2','cand-3','cand-1']`（`14:00` 居首），当前轮硬约束覆盖历史偏好（`hintAliases=[]` 仅 `09:00`）；`REVOKE` 后 `REVOKED v=2 value=NULL`（重启后墓碑未复活）。只读多轮协商冲突 `WAITING_USER v=3`、SSE 快照 `/3`、`Last-Event-ID /1` 续传 `['/2','/3']` 零重复、`REJECT` 保旧并推增量 `/4`、放宽+`ACCEPT` 达 `TRIAL_READY`；控制链 `PAUSE->SUSPENDED->RESUME->RUNNING->CANCEL->CANCELLED` 且终态 SSE 重连 `204`；注入拦截于 `WAITING_USER/CLARIFY_REQUIRED`；新登录/他患者访问 `403/404`；5 个只读 Run `checkpoint==event==run_version` 且 `ro_appts_for_p5=0`。
  - **组 3/4 与重启恢复（`02-g3-g4.log`、`02b-restart-recover.log`、`02c-g3-g4-pg-audit.log`，均 exit 0）**：`TRIAL_READY` → `bookings`（`s1=201`/`s2=201` 重放、`opts=3`）；真实 `schedule_plan (purpose='AGENT')` 被普通 `POST /holds` 拒收（`400 INVALID_INPUT`）；两步授权（错摘要 `409`/重放 `200`/异载荷 `409`）→ `HELD v=3` → `BOOKED v=5`，普通 `GET /appointments/{id}` 与真实 `operation_receipt` 幂等键 `GET /booking-operations/CONFIRM` 核验一致；`F13-10 STOP` 保预约 `CONFIRMED`；第三方抢占后旧挑战拒 `409`（`active_hold_id=NULL` 零泄漏）；重启 `PID 2` 后 `GET/RECOVER 200` 且 `dupCommits=0`（`CREATE_HOLD=1/CONFIRM=1`）。Agent 变更：歧义部分取消→`NEEDS_CLARIFICATION (v1)`、改约 `REJECT` 零修改、`ACCEPT` 升 `v2 (correction_of=t)`、`CANCEL` 升 `v3 (correction_of=t, cancelled_active_allocs=0, reserved=2)`。
  - **交付与清理**：原位更新 [系统联调接口覆盖.csv](../验证记录/系统联调接口覆盖.csv)（本批 `13/13`，累计 **`154/154`** `/api` `PASS`，`0` `/api` `NOT_RUN`，仅 `UI/Frontend` 维持 `NOT_RUN`），新建 [系统联调-D-INT-05.md](../验证记录/系统联调-D-INT-05.md) 与 `int05-state.json`，原始日志 `backend/.verify-logs/d-int-05/`。已停 `PID 1/2` 并确认 `PORT_18080_NO_LISTENER`，保留 PG/Redis/MQ 与隔离库；零生产源码/迁移/方案区/ADR 修改，未提交 Git，未启动 `D-INT-06`。

### D-INT-04 现场履约、事故恢复与多方审批（M6 后系统联调，审查通过，r1）

【方案区 · 方案 D】

- 2026-12-29 方案 D 审查结论：**审查通过（0 P0 / 0 P1 / 0 新 P2）**。已核对 `系统联调-D-INT-04.md`、154 项接口覆盖 CSV 及 `backend/.verify-logs/d-int-04/` 原始日志：在 Linux Docker 正式应用容器中完成全部 4 组与 23/23 操作实证（DAG 履约与 `actual_usage`/库存配额转换、15s 缓冲与自动 `EXAM_OVERRUN`、真实 OR-Tools CP-SAT `pid=4266/4391` + 恢复 SSE、双人 SoD/患者 `DECLINE`/事实漂移 `STALE` 整批保旧/原子发布与 `correction_of`、人工工单 `UNVERIFIED_RESOLUTION_EVIDENCE` 核验与显式结案），PG 终态零报错，无需源码返工。
- 原派发说明（保留）：负责人授权联调与逐批修复。执行 [模块11前全系统业务联调 r4](../项目设计/模块11前全系统业务联调方案.md) §7（复用隔离库 `ms_int_20261229_int01` 与 `int03-state.json`，覆盖全部 23 项现场履约、延误、多预约事故恢复、Linux Docker 真实 CP-SAT 恢复求解与 SSE、双人运营审批、患者同意、事实漂移整批保旧、人工工单、资源授权恢复与显式结案操作）。
- 严格遵守 §4 六维完备性底线；如遇本链真实缺陷可最小修复并仅跑受影响定向回归，记录 `INT-04-XX`；无新迁移、无新路由、无新权限、无付费模型。
- 原位增量更新 `docs/验证记录/系统联调接口覆盖.csv`（累计 141/154 + 基础设施项），新建 `docs/验证记录/系统联调-D-INT-04.md`，归档 `backend/.verify-logs/d-int-04/` 与 `int04-state.json`。完成即停，不执行 D-INT-05～06 或模块 11。
- 已预排未派发：D-INT-05 智能协商与授权交易，D-INT-06 安全降级与系统收尾。

【执行区 · 执行 D】

- **2026-12-29 D-INT-04 r1 执行完成（4 组全绿，23/23 操作 `PASS`，零源码缺陷，待方案 D 审查）**：单一正式 `medslot-server` 运行于 Linux Docker `medslot-int04-server`（挂载 OR-Tools 9.15 Linux CP-SAT 类路径，端口 `18080`，复用 `ms_int_20261229_int01`、5 条隔离 MQ 队列；冷启 `postgres/rabbitmq/redis` 全 `UP`；前置按 SQL 初始化租户 A `recovery_approval_policy` 为 `ALL_CHANGES_REVIEWED`）。
  - **组 1（`01-g1-fulfillment.log` & `01b-g1-pg-audit.log`，`PG_AUDIT_G1_EXIT=0`）**：`GET /exam-tasks`（`PATIENT 403`）、未签到/未分派/前驱未完/最小间隔（按实际完成时刻严格校验）、`INV-07` 在检并发 `start 409` 与不可取消、`INV-08` 已完成不可改约、`actual_usage` 6 条闭环、`stock_balance 1/1` 与 `quota_balance` `held->used` 准确转换、DAG 预约 `COMPLETED v4`；15s 缓冲内零误触发，越过缓冲后 `0.896s` 精确写入 `exam_task_delay_impact` 与自动 `EXAM_OVERRUN` 事故。
  - **组 2/3（`02-g2-g3-incident-publish.log` & `02b-g2-g3-pg-audit.log`，`G2G3_EXIT=0`、`PG_AUDIT_G2G3_EXIT=0`）**：`POST /incidents`（`PATIENT 403`、同键重放、`INV-06` 即时 `UNAVAILABLE` 拒新 Hold `409`）、真实 MQ 背景分析（`incident-recovery-analyzer=20`）、真实 Linux CP-SAT 恢复求解（硬锁 EQ1 时严守返回 `MANUAL_REQUIRED`，开放 EQ2 后 `pid=4266/4391` 返回 `READY OPTIMAL plans=3`）、SSE `RECOVERY/.../3` + `Last-Event-ID 204` + `PATIENT 403`；双人 SoD、缺同意 `409`、患者 `DECLINE` 与跨人隔离、Review #2 `INV-09` 事实漂移整批保旧（`STALE v4`）、Review #3 原子发布（`COMMITTED v4`，双预约同步 `v2`，`EQ1 held=0 / EQ2 held=2 / CONSUMABLE 2/0`，`RECOVERY_RESULT correction_of=t`）。
  - **组 4（`03-g4-cases-resolve.log` & `03b-g4-pg-audit.log`，`PG_AUDIT_G4_EXIT=0`）**：单机无替代返回 `MANUAL_REQUIRED` 自动建工单；`F10-18` 未清 `resolve` 拒 `409`；非授权 `resource-recovery` 拒 `403`、授权 `op1` 分阶段恢复 `AVAILABLE`；3 张工单经 `ASSIGN->ACCEPT->CLOSE` 核验闭环（误传 `reviewId` 遭 `UNVERIFIED_RESOLUTION_EVIDENCE` 拦截，改传 `commitId` 通过）；两起事故均显式置 `RESOLVED v4/gen3`（含重放），`solo_active_alloc=0`、`g1_completed_tasks=2`。
  - **交付与清理**：原位更新 [系统联调接口覆盖.csv](../验证记录/系统联调接口覆盖.csv)（累计 **`141/154`** `/api` 操作 + 4/5 基础设施项 `PASS`，13 项 `NOT_RUN`），新建 [系统联调-D-INT-04.md](../验证记录/系统联调-D-INT-04.md) 与 `int04-state.json`，原始日志 `backend/.verify-logs/d-int-04/`。已停删临时容器 `medslot-int04-server` 并保留 PG/Redis/MQ 与隔离库；零生产源码/迁移/方案区/ADR 修改，未提交 Git，未启动 `D-INT-05`。

### D-INT-03 取消、原子改约、候补与通知联动（M6 后系统联调，审查通过，r1）

【方案区 · 方案 D】

- 2026-12-29 方案 D 审查结论：**审查通过（0 P0 / 0 P1 / 0 新 P2）**。已核对 `系统联调-D-INT-03.md`、154 项接口覆盖 CSV 及 `backend/.verify-logs/d-int-03/` 原始日志：全部 4 组与 11/11 操作真实通过（自重叠改约/INV-05 失败保旧/旧通知纠正、`NEW`/`CHANGE` 候补与链式补位/拒绝/主动退出/30s 自然过期防复活、真实锁阻塞 3 次重试进 `DEAD -> retry -> DONE` 单次重试上限及 AMQP 3 次重复投递去重），PG 全表守恒且零 SQL 报错，无需源码返工。
- 原派发说明（保留）：负责人授权联调与逐批修复。执行 [模块11前全系统业务联调 r3](../项目设计/模块11前全系统业务联调方案.md) §6（复用隔离库 `ms_int_20261229_int01` 与 `int02-state.json`，覆盖全部 11 项取消/改约/候补/通知失败处置操作，含原子改约失败保旧、净差量守恒、旧通知纠正、`NEW`/`CHANGE` 候补与链式补位、拒绝/自然过期/主动退出、真实 MQ 去重与 PG 补偿、ADMIN 通知失败查询及单次安全重试闭环）。
- 严格遵守 §4 六维完备性底线；如遇本链真实缺陷可最小修复并仅跑受影响定向回归，记录 `INT-03-XX`；无新迁移、无新路由、无新权限、无付费模型。
- 原位增量更新 `docs/验证记录/系统联调接口覆盖.csv`（累计 118/154 + 基础设施项），新建 `docs/验证记录/系统联调-D-INT-03.md`，归档 `backend/.verify-logs/d-int-03/` 与 `int03-state.json`。完成即停，不执行 D-INT-04～06 或模块 11。
- 已预排未派发：D-INT-04 履约与事故，D-INT-05 智能协商与授权交易，D-INT-06 安全降级与系统收尾。

【执行区 · 执行 D】

- **2026-12-29 D-INT-03 r1 执行完成（4 组全绿，11/11 操作 `PASS`，零源码缺陷，待方案 D 审查）**：复用隔离库 `ms_int_20261229_int01` 与独立 `medslot-server` JAR（PID `14376`，`127.0.0.1:18080`，5 条隔离 MQ 队列，冷启 `redis/rabbitmq/postgres` 均 `UP`）。
  - **组 1/2（`01-g1-g2.log` & `01b-g1-g2-pg-audit.log`，`G1G2_EXIT=0`）**：自重叠改约+重放+异载荷 `409 IDEMPOTENCY_KEY_REUSED`+篡改/陈旧 `409`+越权 `403/404`；旧通知 `correction_of` 纠正链路；设备停机 `INV-05` 改约失败原预约完整保旧（后恢复 `AVAILABLE`）；取消释放经真实 MQ → `inbox_event` 触发 `NEW` 候补邀请并接受成单，股票/配额/占用精确守恒。
  - **组 3（`02-g3.log` & `02b-g3-pg-audit.log`，`G3_EXIT=0`）**：新增合成患者 R/S；拒绝并 FIFO 递补、主动退出（`WITHDRAWN`）并递补、`CHANGE`（`EARLIER`）差量候补原子换槽且旧通知纠正并链式递补 S、30s 自然过期回收（`EXPIRED`、防复活 `409`、重订成功）全绿；PG 审计 `active_delta_stock=0`、`active_delta_quota=0`、`active_waitlist_delta_guards=0`、`leaked_pending_offers=0`（首轮末步还真实命中 2/2 限额 `LIMIT_EXCEEDED`）。
  - **组 4（`03-g4-auth.log`、`03-g4-dead-mq.log`、`03b-g4-amqp-dedup.log`）**：`GET /notification-jobs` 与 `POST .../retry` 全部鉴权/参数/反例通过；对 `patient_notification` 持短暂 `EXCLUSIVE` 锁并取消 3 次阻塞 `SELECT ... FOR UPDATE`（精确 2s/10s 退避）复现真实 `DEAD (attempts=3, fence=3, TRANSIENT_FAILURE)` → ADMIN `retry` `202`（重放 `200`，`fence 3->4`）→ 实送 `DONE (fence=5, DELIVERED)` + 不可变回执 + 二次 `retry` `409`；`PublishDup` 重复投递 3 份信封实测 `inbox=1->1`、`notif=1->1`；全局 `notification_job DONE=59, SUPPRESSED=17, DEAD=0`。
  - **交付与清理**：原位更新 [系统联调接口覆盖.csv](../验证记录/系统联调接口覆盖.csv)（累计 **`118/154`** `/api` 操作 + 4 基础设施项 `PASS`，36 项 `NOT_RUN`），新建 [系统联调-D-INT-03.md](../验证记录/系统联调-D-INT-03.md) 与 `int03-state.json`，原始日志 `backend/.verify-logs/d-int-03/`。已停自启 Java 进程并保留 PG/Redis/MQ 与隔离库；零生产源码/迁移/方案区/ADR 修改，未跑全量历史/压测/R4/模型，未提交 Git，未启动 `D-INT-04`。

### D-INT-02 资源配置、组合求解与预约交易（M6 后系统联调，审查通过，r1）

【方案区 · 方案 D】

- 2026-12-29 方案 D 审查结论：**审查通过（0 P0 / 0 P1 / 0 新 P2）**。已核对 `HighCostAdmission.java`、`IncidentConfiguration.java`、`系统联调-D-INT-02.md`、154 项接口覆盖 CSV 及 `backend/.verify-logs/d-int-02/` 原始日志：阶段 A 两项 P2 源码整改（Redis 冷启探活 `UP`、5 条 MQ 队列全隔离）与四项 01 补验闭环，阶段 B 64/64 操作、全部反例/竞态/自然 120s 过期回收及 Linux Docker 真实 CP-SAT（Rank #2 落库 + 真无解 + 1ms 超时 `UNKNOWN`）均实证通过，无需代码返工。
- 原派发说明（保留）：负责人授权联调与逐批修复。执行 [模块11前全系统业务联调 r2](../项目设计/模块11前全系统业务联调方案.md) §5（含阶段 A 整改/补验 + 阶段 B 64 项接口覆盖、DAG/耗材/配额/跨日/进度 SSE、并发/过期/陈旧竞态及 Linux Docker 真实 CP-SAT 选第 2 名与超时保护）。
- 阶段 A 明确授权修改 3 处局部文件：`HighCostAdmission.java`（`INT-01-02` 冷启 Redis 单胜者短探活）、`IncidentConfiguration.java`（`INT-01-03` 新增可配置 `medslot.incident.mq-namespace`，向后兼容默认 `medslot-<schema>`）及 `backend/README.md`（`INT-01-01` CLI `install` 说明），并仅跑直接受影响定向回归；无新迁移、无新路由、无新权限、无付费模型。
- 阶段 B 复用隔离库 `ms_int_20261229_int01` 与租户 A/B，原位增量维护 `docs/验证记录/系统联调接口覆盖.csv`，产出 `docs/验证记录/系统联调-D-INT-02.md`、`backend/.verify-logs/d-int-02/` 与 `int02-state.json`。完成即停，不执行 D-INT-03～06 或模块 11。
- 已预排未派发：D-INT-03 变更候补通知，D-INT-04 履约与事故，D-INT-05 智能协商与授权交易，D-INT-06 安全降级与系统收尾。

【执行区 · 执行 D】

- **2026-12-29 D-INT-02 r1 执行完成（阶段 A 整改补验 + 阶段 B 64/64 接口与 Linux Docker CP-SAT 全绿，待方案 D 审查）**：
  - **阶段 A 闭环**：修复 `HighCostAdmission.redisStatus()`（`INT-01-02`，复用 CAS/50ms/1s 退避，冷启未触发高成本前 `components.redis="UP"`）、`IncidentConfiguration` 新增 `medslot.incident.mq-namespace`（`INT-01-03`，5 条联调队列全隔离）及 `backend/README.md`（`INT-01-01` `install` 说明）。定向回归 `01-phaseA-targeted-it.log` 全绿（domain **135/135**、infra **7/7**、server unit **7/7**、`AppDrivenIncidentWorkerIT` 1/1、`TenantObservation02E2EIT` 4/4、`RedisReconnect02IT` 2/2），重装 JAR（`02-build.log`）。补齐 4 项漏项：零报错 PG SQL、4 条 `running` AMQP 连接（拉式 `basicGet`）+ 5 条隔离队列 + 即时 Redis 双桶与 `PTTL`（4474ms/4318ms）、`CREATE_HOLD` 幂等重放、缺日历/配额拒算 `INFEASIBLE_IN_CANDIDATE_DOMAIN`。
  - **阶段 B 五组全绿**：组 1/2 **63/63**（`04-g1-g2.log`：陈旧 `409`、最后 ADMIN `409`、技师停用 `401` 与 `assignable:false`、`EXAM_STAFF` `403`、改密 `401/400/204/401/200`、DAG 成环拒收、维护窗排斥、停机阻断旧 Plan、诊断检索与 `rule-refresh`）；组 3/4（`05-g3-g4.log` & `05b-g3-g4-pg-audit.log`：`sameDayRequired`/`allowCrossDay`、进度 SSE + `Last-Event-ID 204` + Q 隔绝、双人屏障 `[201,409]`、耗尽保护、篡改 `409`、自然 120s Hold 过期回收与 `reserved=1/consumed=0`）；组 5 Linux Docker OR-Tools 9.15（`06-g5-cpsat.log` / `06b` / `06c`：`AUTO` 路由直达真实 **`CPSAT`**、选 Rank #2 确认 5 项单 `15 alloc / 20 guard / 5 stock`、真无解返回 `INFEASIBLE`、`solve-budget-ms=1` 返回 `UNKNOWN / BUDGET_EXHAUSTED`）。
  - **交付与边界**：增量更新 [系统联调接口覆盖.csv](../验证记录/系统联调接口覆盖.csv)（累计 **`107/154`** `/api` 操作 + 4 基础设施项 `PASS`，47 项 `NOT_RUN` 归 `D-INT-03～06`），新建 [系统联调-D-INT-02.md](../验证记录/系统联调-D-INT-02.md) 与 `int02-state.json`，原始日志 `backend/.verify-logs/d-int-02/`。临时 Java/Docker 应用进程已全停，保留 PG/Redis/MQ 与隔离库；零 P0/P1 新增缺陷，未跑全量历史/压测/R4/模型，未动方案区与 ADR，未提交 Git，未启动 `D-INT-03`。

### D-INT-01 整服冷启动与首次预约（M6 后系统联调，有限通过，r1）

【方案区 · 方案 D】

- 2026-12-29 方案 D 审查结论：**有限通过（0 P0 / 0 P1）**。已核对验证记录、154 项接口覆盖 CSV、原始运行/审计日志及相关生产源码，认可冷启动、两租户隔离、Python+MQ+Worker 只读试算、P/Q 冲突、唯一预约确认、MQ 自动通知、重启重放及 `114/154` 契约零差异。两项 P2 源码小整改（`INT-01-02` Redis 冷启探活、`INT-01-03` 事故 MQ 前缀配置）、`INT-01-01` 文档补充及四项 01 核查/负例漏项（正确 PG SQL 查 `booking_span_guard`/`durable_timer`/`operation_receipt`、运行中 MQ `consumers>=1`、即时 Redis 键抓证、缺配置拒算与 `CREATE_HOLD` 重启重放）已合并至 `D-INT-02` §5.1 阶段 A 一并闭环，不另开 `D-INT-01 r2`。
- 原派发说明（保留）：负责人授权联调与逐批修复。执行 [模块11前全系统业务联调 r1](../项目设计/模块11前全系统业务联调方案.md) §1、§2、§4。贯通模块1～4、8～10，验证真实进程、隔离库、自动 Worker、两租户和预约承诺恢复，建立全接口台账。可修复本链实际缺陷并做必要定向回归，不新增产品功能、权限、测试后门或性能实验。首批完成即停。

【执行区 · 执行 D】

- **2026-12-29 D-INT-01 r1 执行完成（整服冷启动与首次预约全绿，待方案 D 审查）**：独立库 `ms_int_20261229_int01`（V1～V62 共 61 条迁移 0 失败）、`InitializeTenant` 建 A/B 租户（首次/幂等/异密码冲突均验）、独立启动正式 `medslot-server` JAR（`127.0.0.1:18080`，`identity,dev-openapi`，9 开关全 `true`，隔离 Redis/MQ 前缀，`45672`）。
  - **六步真实 HTTP 闭环**：PID 1 (`31916`) 完成认证隔离/退出重放 `401`/审计、科室人员设备房间项目规则配额任务单、真实 Python+MQ+Worker 只读试算（`TRIAL_READY`/`JAVA_SINGLE_TASK`/`VALID`/`trialCandidates=3`/跨会话 `403`/零预约写）、P 预占 `201`+重放 `200`、Q 冲突 `409 STALE` 与不可见 `404`、P 确认 `201`+重放 `200`（`quota_balance` 3 桶 `general_held=1, general_used=0` 不二扣）、回执/详情/历史、MQ 自动站内通知 `DONE` 与首次已读 `200`、观测摘要与事件；PID 2 (`7076`) 重启复验零重复迁移、重放确认返回原预约、余额与通知数不变。
  - **接口台账与观察**：生成 [系统联调接口覆盖.csv](../验证记录/系统联调接口覆盖.csv)（三态 `101/139 ⊆ 108/148 ⊆ 114/154 == live 114/154`；本批 **43/154** `/api` 操作 + 3 非 `/api` 基础设施项 `PASS`，111 项 `NOT_RUN` 归 `D-INT-02～06`）。记录两项 P2 观察：`INT-01-01`（`InitializeTenant` 需先 `install` 最新 `medslot-domain`）、`INT-01-02`（冷启未触发高成本请求前 `components.redis` 懒连接报 `DEGRADED`），以及 `IncidentMqPipeline` 无前缀配置（固定 `medslot-medslot`）。Linux CP-SAT 留 `D-INT-02`，无 Vue 工程记 `UI NOT RUN`。详证与可复用谱系见 [系统联调-D-INT-01.md](../验证记录/系统联调-D-INT-01.md)，原始日志 `backend/.verify-logs/d-int-01/`。
  - **边界**：零生产源码/迁移/方案区/ADR 修改，零付费模型调用，PID 1/2 均已停止并保留隔离库与脚本；未提交/推送/重置 Git，未启动 `D-INT-02`。

### D-M10-02 安全审计与运行观测（M6-T01/T02，后端定向 VERIFIED，r1）

【方案区 · 方案 D】

- 方案 D 已审查 31 份锁版摘要与定向证据，认可后端切片，见联调方案 §1。教材、前端及整服联调分列。
- F18、F19 关联整改、F20-01～08。按[详细设计 r1](../项目设计/安全审计与运行观测.md) §1 执行 A1 Redis 重连保护和 A2 安全证据复核。A 完成后直接执行 B §2～4，完成 ADMIN 两个只读查询、脱敏观测保留与跨进程追踪。V62 预留，核实迁移目录及 A/D 清单后在执行区登记再建。无模型调用，不启动模块11。

【执行区 · 执行 D】

- **V62登记（2026-12-29，创建前）**：再次核对迁移目录最大V61、A清单无V62冲突，登记V62供本批观测表及Outbox可空关联列；保持既有迁移和安全审计不变。关联文件为observation新包、身份过滤器、Outbox/MQ/通知及Agent只读执行、求解阶段、两个ADMIN只读操作及定向测试。

- **2026-12-29 D-M10-02 r1：A、B实现及必要真实验证完成，后端定向VERIFIED，待方案D审查。** 此执行区为最新事实，方案区历史状态头不改。A1红测16并发16连接/8455ms，CAS单胜者及代次摘除后1连接/约53ms；原Lua/本机降级保留。A2 F18-01～10逐项核对，复用既有审计和业务回执，不新建审计平台。
- B新增V62及ADMIN两GET；1024有界采样、普通连接独立刷写、24h限量清理、固定枚举脱敏，停用不影响业务；HTTP→预约→Outbox→真实RabbitMQ/Inbox→通知及Agent Run→工具均有因果关联。COMMITTED只在根事务提交后采集；失效/回放/未知不伪造成功。
- 14受影响回归：domain2、infra IT14（含MQ10）、server unit4+IT28全PASS；15 unit4+IT10、16 IT6、17 unit4+IT2均PASS且零跳过。真实确认/回放/冲突、观测失败仍提交、普通连接饱和不借保留、租户/角色/游标/清理边界通过。三态契约101/139、108/148、114/154；18/19新增Schema断言暴露旧全局覆盖与共享cursor Schema污染，修复后20 unit4+IT4全PASS、21静态契约核对PASS；22保留31份生产源摘要。
- [唯一验证记录与B/C交接](../验证记录/D-M10-02-安全审计与运行观测.md)，原始日志backend/.verify-logs/d-m10-02-r1/，复验.ps1可重现。本轮未跑完整R4/历史故障矩阵/大规模压测/无关CP-SAT/收费模型；采样可能丢失，不作权威审计或业务成功依据。模块10教材待B、前端待C，不称完整模块交付；不修改方案区/ADR、不提交Git，不开始模块11，等待方案D本批审查。


### D-M10-01 核心交易过载保护与预占冷却（M6-T02，关联 M6-T01，后端定向 VERIFIED，r1）

【方案区 · 方案 D】

- F19-01～08/10 直接相关链路，F18-07/10、F20 必要观测，保护 C1/C3/C4。按[详细设计](../项目设计/核心交易过载保护与预占冷却.md) §1 完成 A 基线、纯算法与必要测试。随即完成 B（§2～5 生产接线和定向验收），不在 A 段后停止。无新增权限或路由，V62 仅在 B 经查询计划证明需要索引后核号登记。无在线模型，不消耗调用次数。
- 方案 D 已核对源码和分轮证据，认可后端定向切片。Redis 并发首连风险随 D-M10-02 §1 验证。

【执行区 · 执行 D】

- **2026-12-29 D-M10-01 r1：A、B后端实现及必要真实验证完成，待方案D审查。** 核对已有工作区、A/D清单及实际最大V61，未建V62；小夹具EXPLAIN已有索引0.229ms，未证明新增索引需要，不外推大租户历史性能。
- 普通/Agent共用患者锁内900秒/3次自然到期冷却；回执、用途与现行规则、原活动上限先行。候补排除、未扫HELD计入、并发拒绝、同键成功先回放、窗口退出及库存/占用/成功事件均真实验证。Agent确定拒绝有REJECTED终态、retryAt/服务台指引及Job DONE，不自动重领。
- Redis双桶Lua原子扣减、固定操作准入、50ms短截止、本机半容量/速率且4096项有界降级；实例4/机构2前台计算，Worker按机构空位领租。连接N32/R4双闸精确保护确认/取消/设备或人员安全操作及认证，未知PG结果仍查权威回执。无新接口/权限/表/模型/队列平台。
- 基线02：N4普通4占满，确认认证500/276ms，释放后同键唯一；13保护后普通3占满，确认201/219ms，同时取消/设备和人员停用可提交、普通请求503，许可全还。测试专用PG失败不落Hold/回执；Redis专用中继断连/恢复，未停删共享容器或变更时钟。
- **13受影响集合：领域2、Server35 PASS，0失败/错误/跳过，BUILD SUCCESS。14最后收尾：领域2、Server13 PASS，0失败/错误/跳过。** 三态OpenAPI99/137、106/146、112/152，真实Schema/Retry-After与生产文档开关验证；15最终导出目录和Redis坏状态专项Server3/3 PASS；16三态Schema/引用/错误及源码摘要检查PASS，diff --check=0；最后Worker独立边界17领域2+Server11、18真实前台满载下4 Run完成/零额外重试专项1/1 PASS。
- [唯一验证记录与B/C交接](../验证记录/D-M10-01-核心交易过载保护与预占冷却.md)，原始日志backend/.verify-logs/d-m10-01-r1/及复验.ps1。未跑大规模压测/千组Oracle/完整R4/无关历史/MQ/CP-SAT/投影全量/模型，未改部分具名引用旧证据；降级为单实例保障。模块10教材由B整合、C未联调，不称完整模块交付。不改方案区/ADR，不Git提交推送重置，D-M10-02未派发、未开始。
### D-M09-02 预约与重排进度恢复及通知失败处置（M4-T01/T03，C4，后端定向 VERIFIED，r1）

【方案区 · 方案 D】

- F15-04/08/11/12、F16-06/11/13/14、F18、F22-07/13/14。A 先做 §1 复现及现有授权内整改和 §2 纯游标裁决。A 完成后直接执行 B，完成持久化、SSE 与受限重试。V61 预留，创建前核实两清单与实际迁移，登记执行区。只跑 §5 定向验证，不建通用调度系统。
- 上批分轮认可，C2 已实际消费，保留草稿边界。方案 D 复核 V61、实现与日志，认可后端定向验收，详见[下批 §1](../项目设计/核心交易过载保护与预占冷却.md)。模块9 可交 B 整合教材、C 联调，完整交付待闭合。

【执行区 · 执行 D】

- **2026-12-28 D-M09-02 r1：后端实现与方案§5必要真实验证完成，待方案D审查。** 本执行区为最新执行事实，方案区及其历史状态头不改；不自动进入模块10。
- V61创建前核对实际最大V60及A清单无冲突并登记。已实现两类持久进度/事件、存量恢复Job基线、通知opaque jobRef和单次不可变重试回执；未修改V60、交易/MQ协议、Agent SSE或授权规则。
- 整改已实测：签到预计开始后移、前置完成使预计开始由未知变已知均同事务追加纠正，末端异常唤醒回滚；通知插入冲突按回执区分DONE/SUPPRESSED；确认HARD非收紧REPLACE无宿主授权要求确认且集合不变。USER_DRAFT主动修改允许试算已按方案认可，不再列为待解决缺陷。
- 普通预约保留同步、可选X-Progress-Id；Plan/最终进度同根，保存失败零成功帧、超时旧写拒绝。恢复进度跟随原Job状态/Fence，真实过租新代次完成、旧代次零推进。SSE真实断线重放/reset、权限/登出/204及有界许可通过。
- ADMIN仅查最小失败摘要；仍有效的瞬态DEAD可同根推进Fence并留一份回执。真实失败至DEAD、双连接竞争、TCP响应丢失重放、PG一次送达、旧Fence/第二次人工重排/过期邀请/被取代来源拒绝均通过。
- 08联合回归领域4/4、迁移2/2、Server17/17 PASS，0跳过；09最后游标/生命周期定向领域4+Server3 PASS；10三态导出3/3、11Schema静态检查PASS。早期红测和测试夹具错误均保留，不混称同轮全绿。默认99 paths/137 ops、只读106/146、执行112/152，四新增操作及可选头/Schema已实际导出。
- [唯一验证及B/C交接](../验证记录/D-M09-02-预约与重排进度恢复及通知失败处置.md)，原始日志backend/.verify-logs/d-m09-02-r1/，含复验.ps1。未跑无关全量、MQ/Redis/Linux专项、模型、整服杀进程及独立慢网络/32连接压力；已验证超时及重建服务扫描，不自动续算。模块9教材待B整合、前端未联调，不宣称完整产品交付。

### D-M09-01 患者站内通知与过期纠正（M4-T01/T03，C4，IN_PROGRESS，r1，剩余复核见 D-M09-02 §1）

【方案区 · 方案 D】

- F16-01～10、F10-16、F15-01～11 通知子集、F18 本人隔离、F22-07/13/14。A 立即执行 §1 的离线 C2 补验和 §3 纯裁决用例，无外发、无迁移。08 r2 认可已测时间修复及提取统计，真实第二轮尚缺证据。保留历史执行区。
- A 后直接完成 B 的 §2～6，V60 预留，创建前再对照 A/D 清单和实际迁移并登记。两个本人操作、一个站内渠道。本批已授权站内通知持久化、消息接线及本人 HTTP。无新增角色、通用任务平台或外部发送。只按 §6 定向回归。完成后停审，候选 D-M09-02 求解和重排进度恢复与失败任务处置，未派发。

【执行区 · 执行 D】

- **2026-12-28：本批开发及必要真实验证完成，待方案D审查。** 仅通知后端切片，未宣称模块9整体/教材或前端联调完成；不启动D-M09-02。方案区及其历史状态头保持原文，本执行区反映最新事实。
- V60登记：创建前核对实际最大V59及A清单无冲突；已创建两表、同事务Outbox登记、延误持久变化/撤销唤醒，无历史补发。新增本人GET通知与PUT首次已读；正式业务收件人、安排及邀请有效性均回PG复核。
- 真实PASS：领域4；迁移升级/业务回滚/双连接栅栏/三次收口；通知PG/HTTP6；应用MQ候补1与候补指定2；恢复按人5位、共享延误缓冲与260任务断点定向回归；三态OpenAPI与生产关闭。22为迁移1+Server9全通过，23最后MQ/提交未知2通过，26三态导出3通过，27Schema静态通过，28最终HTTP1通过，29延误信封/迁移各1通过，30真实邀请优先/普通名额闭环1通过，31静态检查通过。21曾因canonical字段误读失败，保留红绿，不冒充整次通过。
- 实际导出默认95 paths/133 operations、只读102/142、执行108/148；唯一PatientNotice Schema、字符串版本、limit≤50、权限/错误响应已核。B/C取材和完整修改清单见[唯一验证记录](../验证记录/D-M09-01-患者站内通知与过期纠正.md)，原始日志backend/.verify-logs/d-m09-01-r1/，含复验.ps1。
- 模块8离线补验：7条全部消费、C2_r1/r2实际D10:10且非截止约束完整不变，G4/5/6零工具求解，正式写入0。原USER_DRAFT明确替换直接TRIAL_READY、无新pending，“再次确认”未通过，已追加原08记录，未绕过确认或改全局安全语义，交方案核对。
- 延误真实覆盖影响变化及清除；无可信预计开始变化专项证据，不宣称该分支通过；含now的动态预计结束不写通知摘要。完整R4/无关历史矩阵、Redis、Linux CP-SAT、模型调用与前端联调NOT RUN。详细边界及教学交接见验证记录。

### D-M08-08 智能预约模型提取与只读协商验收（M5-T01/T03，C5，IN_PROGRESS，r2，剩余离线补验见 D-M09-01 §1）

【方案区 · 方案 D】

- r2 复核认可 07 整改及基础回放，未认可 10:10、完整模型回放和预算排他。F11、F12 只读协商、F18、F22-08～10/12～14。直接修原断言、约束保真、账本与采样回放，按 §8 最小验证。允许仅采样进程私读已忽略且未跟踪的 deploy/.secrets/deepseek.env。不得把聊天旧密钥写入任何文件。无新迁移、接口、权限或生产模型调用。
- B 已获批，仅限独立采样进程使用轮换后的新密钥，deepseek-flash 合成验收集全批累计最多 8 次、1 元，失败计次，不自动重试。缺环境先完成离线工作并报缺口。结束后交 B/C 并停审，完整 R5 留模块11。不得自动领取模块9。

【执行区 · 执行 D】

- **2026-12-28 D-M08-08 r2 完成（合成协商纠偏 + 8/8 真实采样 + 真实采样包 Java/PG 回放全绿；执行 D 自查，待方案 D 审查）**：
  - **r1 勘误与 §6/§7 修复**：记录 r1 `04-replay-e2e.log` 实测 `12:00`（非 `10:10`）根因。红测基线 `01-r2-red.log` 复现缺失独立硬日窗口；修复 `ConflictDiagnosticsAndWhatIf.java`（取全部已验证见证最紧 `min f(w)`）、`deepseek_proposal.py`（硬锚点/越权拦截、`TARGET_TYPE_MISMATCH`、`"甲设备"` 唯一绑定、独立硬日窗口）、`replay_runner.py`（四元组强制绑定与跨进程 `state_path`）、`deepseek_eval_sampler.py`（env 优先再私读 `.gitignore` 忽略的 `deploy/.secrets/deepseek.env`、唯一账本跨进程锁、`Decimal` 保守计费、20s 截止、全账本确定性重建）及 `runner.py`（修复 `OUT_OF_DOMAIN/UNSUPPORTED` 漏传 `unsupported` 导致落入无约束求解的问题）。
  - **真实 DeepSeek 采样与回放**：`backend/.verify-logs/d-m08-08-r1/deepseek-budget-ledger.json`（8/8 额度用尽、零重试、`model="deepseek-flash"`）：7/8 `OK`（`C1_r1`/`C2_r1`/`C1_r2`/`C2_r2`/`C4`/`C5`/`C6`），`C3` 安全拦截（`MISSING_HARD_ANCHOR`）；汇总 **`TP=8, FP=0, FN=1`，`micro F1 = 16/17 = 0.941176`**，输入 `3252` tokens（命中 `1277`/未命中 `1975`）、输出 `488` tokens，保守上限费用 **`0.00790508` CNY**（预留和 `0.098304` CNY ≤ `1.00` CNY）。验证：`medslot-domain` **125/125**（`02-domain.log`）、`AgentReadOnlyStream05R2E2EIT` **4/4**（`04-offline-e2e-and-05r2.log`）、Python `test_deepseek_proposal.py` **7/7 OK**（`03-python-unit.log`）、`AgentModelExtractionReplay08E2EIT`（离线 + 真实采样包 5 组 `G1/G2/G4/G5/G6`）**2/2 PASS / 0 FAIL / 0 SKIP**（`06-live-bundle-java-replay.log`，`G1` `10:00 -> 10:10` 验真、`zeroWrites=true`）。
  - **交接与边界**：详证见[D-M08-08 验证记录 §5](../验证记录/D-M08-08-智能预约模型提取与只读协商验收.md)；`deploy/.secrets/deepseek.env` 已按负责人指令写入并保持忽略/未跟踪（建议后续轮换）；完整 R5 归属模块 11。未动方案区与 ADR，未 Git 提交/推送，未启动模块 9。
- **2026-12-28 D-M08-08 r1 A 段完成、B 段停在外发前等待新密钥（执行 D 自查；待方案 D 审查）**：按[方案](../项目设计/智能预约模型提取与只读协商验收.md) §1～§4 与已采纳 [ADR-009 `#deepseek-eval`](../架构决策/决策009-评测口径.md#deepseek-eval) 执行。
  - **A 段（§1 整改 + §2 协议与离线回放 + §4 定向验证）**：先红（`01-s1-red.log` 复现标量 `"true"` 返回 `200` 及单行覆写 `BUDGET_EXCEEDED` 返回 `VALID`）后绿：`RecoverableAgentRuntimeService` 补齐 4 种可求助终态 `CKPT_V2` 链与 `phase` 验真、`finalizePermanentFailureInTx` 状态继承与 `PROVEN_INFEASIBLE` 三方摘要严格绑定（无 `lastToolRef` 回退）；`PatientTimePreferenceController` 补齐节点级原始标量类型校验与 `TimeOfDayPreferenceResponse` 明确 OpenAPI Schema；`runner.py` 抽出纯函数 `emit_turn_from_extraction`，新增 `deepseek_proposal.py`、`replay_runner.py`、`deepseek_eval_sampler.py` 与 `test_deepseek_proposal.py`。`02-s1-green-replay-and-openapi.log`（其余 7 类 **12/12 PASS**：`07E2EIT` 3/3、`05R2E2EIT` 4/4、三态 OpenAPI `93/131` / `100/140` / `106/146` 与 `ProductionDocsIT`）、Python 单测 `03-python-unit.log`（**7/7 OK**）、真 Python→Java→PG 回放 `04-replay-e2e.log`（**1/1 PASS**，含敏感性、越权拒收、零正式写入）。
  - **B 段（`BLOCKED / NOT RUN`，外发前停住）**：当前环境无 `DEEPSEEK_API_KEY`，聊天披露旧密钥未读取/未使用/未落盘；最小人工轮换与私有进程采样命令见[D-M08-08 验证记录](../验证记录/D-M08-08-智能预约模型提取与只读协商验收.md)（同步追加 [D-M08-07 §4 勘误](../验证记录/D-M08-07-智能预约本人时段偏好与人工协调入口.md)）。
  - **边界**：无新表/迁移/生产模型外发，未动方案区与 ADR，未 Git 提交/推送，未启动模块 9。

### D-M08-07 智能预约本人时段偏好与人工协调入口（M5-T01/T02，C5 支撑，IN_PROGRESS，r1）

【方案区 · 方案 D】

- [D-M08-07 r1 智能预约本人时段偏好与人工协调入口](../项目设计/智能预约本人时段偏好与人工协调入口.md)。06 r2 授权整改审查通过，保留原始证据。F14-05～08、F12-15、F18。A 可执行纯排序与现有只读快照人工求助指引，按 §4 验证。无跨窗口依赖。仅线下指引不代表 F17 线上工单。
- A 后直接执行 B，无需再次确认。一个偏好键、三个操作、一个关系表。V59 预留给本批，创建前复核 A/D 清单和实际迁移并登记。本人明确同意，旧快照不可恢复撤销值。执行 D 负责相关 Java、迁移、OpenAPI 和定向验证，无模型、前端或交易扩展。
- B 完成后停审。下一候选 D-M08-08 DeepSeek 受控接入，未派发。提前提示安全配置、模型与费用。

【执行区 · 执行 D】

- **2026-12-28 D-M08-07 r1 执行完成（执行 D 自查；待方案 D 审查）**：按[方案](../项目设计/智能预约本人时段偏好与人工协调入口.md) §1～§4 与已采纳 ADR-008 `#time-preference` 完成 A、B 全批，止步等待审查。
  - **实现摘要**：A 完成无状态 `TimeOfDayPreferenceRanker`（红转绿 7/7，`medslot-domain` **125/125**）及 `SafeRunSnapshot` 可空 `assistance` / `preferenceHint` 扩展；B 新增 `V59__patient_booking_preference.sql`（`DatabaseMigrationIT` **16/16** 含 `V58→V59`）、复用 `withPatientHoldTransaction` 的 `PatientTimePreferenceService`（条件写 + 强 ETag + 清值留墓碑 + 零值日志）、`RecoverableAgentRuntimeService` 同 RR 连接读时注入（零落库 IR/检查点/账本/Plan/事件）及默认关闭的 `PatientTimePreferenceController`（`GET/PUT/DELETE /api/tenants/{tenantId}/preferences/time-of-day`，`PATIENT` 角色）。
  - **验证与三态契约**：`AgentTimePreferenceAndAssistance07E2EIT` **3/3 PASS**（CRUD/并发 `1×200+1×409`/撤销删除/重启不复活/同 Run 改序 `["cand-3","cand-1","cand-2"]`/显式覆盖/204 同步/真实 `planId`/真实 `PROVEN_INFEASIBLE` 与 `BUDGET_EXCEEDED` 指引）；受影响 9 类 server 回归全绿（含 `AgentReadOnlyStream05*`、`AgentM0806PhaseA*`、`ProductionDocsIT`）；OpenAPI 默认关/错配守卫 **93/131**、只读开 **100/140**（导出 `contracts/http/接口定义-只读协商.json`）、全开 **106/146**（导出 `contracts/http/接口定义-本人预约执行.json`）。详见[D-M08-07 验证记录](../验证记录/D-M08-07-智能预约本人时段偏好与人工协调入口.md)（原始日志 `backend/.verify-logs/d-m08-07-r1/`）。
  - **边界与停止点**：`assistance` 仅线下服务台指引（非 F17 线上工单）；未接入 DeepSeek、未重跑无关交易/MQ/CP-SAT 矩阵、未动方案区与 ADR、未 Git 提交/推送、未启动 `D-M08-08`。以下为上批历史。

### D-M08-06 本人新单与变更的显式授权交互及权威结果恢复（M5-T02、M4-T01/T03、M1-T02～04，C1/C4/C5，IN_PROGRESS，r2）

【方案区 · 方案 D】

- [D-M08-06 r1 本人新单与变更的显式授权交互及权威结果恢复](../项目设计/本人新单与变更的显式授权交互及权威结果恢复.md)。F11-02/09/10、F12-11～14、F13-05～12、F18、F22，联验 F06/F07/F16。05 r2 分项认可，infra 退出 1、证据和只读一致性缺口见 §1，保留执行记录。
- r1 A/B 分项实证见执行区。当前 [D-M08-06 r2 本人确认与交易回执一致性收尾](../项目设计/本人新单与变更的显式授权交互及权威结果恢复.md#exec-r2)，范围 F12-11～13、F13-05～10、F18、F22 故障子集。重点修复动作摘要、接受与命令原子性及崩溃恢复，按 §11 做增量验收。
- ADR006/007/008 patient-execution 限定范围不变，沿用 V58 和现有六操作，无新接口、模型或权限。执行 D 维护必要关联内核，完成停止。D-M08-07 偏好与人工协调入口尚未派发。

【执行区 · 执行 D】

- **2026-12-27 D-M08-06 r2 执行完成（执行D自查；待方案D审查）**：采用原方案§8～11，仅收尾本人确认与交易回执一致性，零新接口/迁移/权限/工具。
  - **红绿与实现**：真实PG/HTTP 2/2 FAIL→2/2 PASS。完整challenge UUID就是actionId；统一PG微秒期限（含业务截止），签发/接受共用计算、锁内比较全部原绑定，旧签发键只返回原challenge。保留身份根事务，提取同连接authorize*/stop InTx，命令、挑战、授权、INTENT及job一次提交；准备/澄清首结果也同事务登记K。并发唯一冲突回滚后核真实胜方；T1提交后领取忙返回可查202，未知先Probe，未提交只允许显式RECOVER按原授权继续。移除上海时区兜底，修复实际PersistedSnapshot.tasks前后展示及影响集合校验。
  - **最终同源实证**：`backend/.verify-logs/d-m08-06-r2/`。49源码对照r1仅3服务+1 E2E变化，45份相同，结束复核0漂移；三态契约摘要一致。`14-final-windows.log`领域状态机**5 PASS**，server三套**22 run / 19 PASS / 0 FAIL / 0 ERROR / 3 Windows CP-SAT SKIP，EXIT=0**，墙钟1701.439s。`15-final-linux-cpsat.log` 06 b4 **1/1 PASS，EXIT=0**，真实CP-SAT五项第二名H→C→BOOKED，容器197.087s。
  - **事务/故障断言**：四动作×五窗口×三次**60/60**，20格各3次，逐次核实际授权/回执、业务行差分、库存配额和V47；另每动作一次真子JVM halt(99)→异PID HTTP恢复，计算重复提交0。六命令末端INSERT失败全回滚；跨Run同键异体、同挑战异键、旧挑战/错视图、STOP/登出双向竞争、自然到期、表单/Agent双向确认均通过；100同键准备全部201且同Run。
  - **交接**：[验证记录§7～11](../验证记录/D-M08-06-本人新单与变更的显式授权交互及权威结果恢复.md)追加r1勘误、实现/事务、失败历史、真实命令、矩阵、耗时和NOT RUN。B据此同步事实及模块教材；C端点/Schema不变，按202及原挑战终态处理。未重跑全量infra/Redis/MQ/升级/R4/SSE/模块5～7/Python/OpenAPI生成及旧03/04 Linux专项，具名引用r1。阅读/编码/调试未独立打点，不虚构精确耗时；已记录可复核区间及测试/文档墙钟。
  - **停止点**：本批后端切片和增量自测通过；模块8完整教材及集中审查未完成，不宣称整模块全部交付。无模型/收费API调用、无key落盘、无Git commit/push/reset；未改方案区或ADR。下一步仅等方案D审查D-M08-06 r2；D-M08-07未派发、未领取。

- **2026-12-27 D-M08-06 r1 执行结果（阶段 A 7 项审查缺口先红后绿与 `infra verify` 退出 0 门禁闭合 + 阶段 B 纯状态机 BFS 深度 8 + 前向迁移 V58 15/15 + 复用模块 4 内核与 `purpose='AGENT'` 隔离 + 6 个默认关闭且强依赖只读开关的 `PATIENT` 正式执行 HTTP 端点 + 三态 OpenAPI `93/131` / `99/137` / `105/143` + 4 类动作真实子 JVM `halt(99)` 崩溃与新 PID HTTP `RECOVER` + Linux Docker 5 项复杂单真 CP-SAT Rank #2 `H→C→BOOKED` + 49 源码 / 3 产物分离锁版全量同源回归 0 FAIL / 0 ERROR，止步方案 D 审查）**：
  - **迁移与环境边界**：核对最大迁移号为 `V57` 且 A/D 无冲突，前向新增 `V58__agent_patient_execution_challenges_and_commands.sql`（`schedule_plan` `purpose='AGENT'` + `agent_run_id` 隔离、`agent_execution_challenge` XOR/单 `OPEN`/不可变触发器、`agent_execution_command` 幂等重放）；`DatabaseMigrationIT` **15/15 PASS**。全程统一使用 RabbitMQ `medslot-mq-a-rabbitmq-1`（`127.0.0.1:45672`），保留两容器与数据卷未停删；独立开关 `medslot.agent.patient-execution.enabled=false` 默认关闭且强依赖 `medslot.agent.ro-stream.enabled=true`（错配组合验证维持 `93/131`）。源码（`00a-locked-source-digests.txt`，49 文件，`mismatch=0`）与 OpenAPI 生成物（`00b-locked-artifact-digests.txt`，3 文件）分离锁版，全部日志持久化于 `backend/.verify-logs/d-m08-06-r1/`。
  - **阶段 A 整改与写前门禁（§1～§2、§7A）**：`AgentM0806PhaseARedIT` 先红（`01-phaseA-red-baseline.log`，3/3 FAIL）后绿（`02-phaseA-red-to-green.log`，3/3 PASS）：升级 `OrderCandidateFacade` 至 `FACTS_V3`（纳入 `usageSubjectVersions`）并补齐 `ReadOnlyNegotiationService` 真实 `roomNames`/`substitutionNote`/`proofScope`；统一 `RecoverableAgentRuntimeService.readSafeSnapshot` 为单次 `REPEATABLE READ, READ ONLY` 事务与 `AgentRunSseStreamer` 同快照 `headSeq`；`verifyLeasedOriginSessionActiveInTx` 加 `FOR SHARE OF s, p, t` 且 T1/T2 失权均封 `FAILED`（`AgentM0806PhaseAE2EIT` 实测 `logoutWins=3 t2Wins=3 pgBlockingObserved=6`、`getStale=STALE sseStale=STALE budget12=OK sseP95Ms=[1:138,8:139,32:185]`）；修复 `MultiConstraintDualPathE2EIT.groupE` 走正式持久化 `SchedulePlanService` 路径，完整 `medslot-infrastructure verify` 退出码 `0`。勘误已追加至[D-M08-05 验证记录 §6](../验证记录/D-M08-05-本人只读协商会话与可恢复事件流.md)。
  - **阶段 B 核心实现（§3～§6）**：新增 `AgentPatientExecutionStateMachine` + `AgentPatientExecutionStateMachineTest`（`depth=8 uniqueStates=226 transitionsChecked=3485 legalEvents=16 illegalEvents=17`）；在 `SchedulePlanService` / `InternalBookingHoldService` 补齐 `purpose='AGENT'` 持久化与普通 Hold 阻断；新增 `AgentPatientExecutionService`（同步单步 `Probe -> Reserve -> TB -> T2`，`GET`/SSE/MQ/Worker 零写触发，`STOP` 保护已预约、`RECOVER` 仅凭权威回执对账）及 `AgentPatientExecutionController` / `AgentPatientExecutionConfiguration` / `IdentityConfiguration`（6 个 `PATIENT` 端点）。
  - **最终锁版全量同源回归（零修改、零跨轮拼接）**：
    - `07-locked-python.log`：Python `unittest` **3/3 OK**；
    - `08-locked-domain-infra.log`：`medslot-domain` **118/118 PASS** + `medslot-infrastructure` **7/7 单测 + 85 IT（83 PASS / 2 Windows CP-SAT 跳过 / 0 FAIL / 0 ERROR）**（`08m27s`，`EXIT=0`）；
    - `09-locked-server-25class-union.log`：`medslot-server` **25 类全量并集 79 run / 72 PASS / 0 FAIL / 0 ERROR / 7 Windows 已知 Linux CP-SAT 跳过**（`42m03s`，`EXIT=0`），含 `AgentPatientExecution06E2EIT`（`b1` Rank #2 + H/C 两步授权 + 100 并发同键 + 用途隔离 + 安全矩阵、`b2` 普通预约改约/部分取消澄清/全量取消保留已完成项、`b3` 4 类动作子 JVM `halt(99)` 新 PID HTTP `RECOVER` `dupCommits=0`）、三态 OpenAPI（`93/131`、`99/137`、`105/143 5/5 OBJECT`）与依赖守卫（`93/131`）、`ProductionDocsIT` 及全部既有 20 类回归（R4 12×10、新单 8×10、变更 10×10、MQ 45672 10+10、模块 7 结案与模块 5 候补）；
    - `06-linux-docker-cpsat-5item-exec.log`：Linux Docker OR-Tools 5 项复杂单真 CP-SAT HTTP 全链路 **1/1 PASS**（`engine=CPSAT rank2=00a51245-f3d5-4ab9-8a33-a2e63d6f7eca tasks=5`，`01m15s`，`EXIT=0`）。
  - **交接与停止边界**：新建[D-M08-06 验证记录](../验证记录/D-M08-06-本人新单与变更的显式授权交互及权威结果恢复.md)并导出三态契约至 `contracts/http/` 供 B/C 交接；未触碰方案区与已采纳 ADR，未执行 Git 提交/推送/重置，未启动 `D-M08-07`，停止等待方案 D 审查。下方 05 保留为历史。

### D-M08-05 本人只读协商会话与可恢复事件流（M5-T01/T02、M4-T01/T03，C4/C5，IN_PROGRESS，r2）

【方案区 · 方案 D】

- [D-M08-05 r2 让患者看到、确认并恢复同一份可信试算](../项目设计/本人只读协商会话与可恢复事件流.md#ro-r2)。保留 r1 §1～7 与执行证据，审查结论见 §8.1。范围为 F11、F12 只读、F13、F14 工作记忆、F15、F16-12/14、F18、F22。补齐本人真实试算、精确条件确认、失权阻断和事件恢复，合并 04 历史约束整改。
- ADR006/007/008 ro-stream 已采纳，默认关闭。执行 D 一并维护必要身份读取、Runtime、投影、Worker、SSE 和 OpenAPI。沿用 V57 及 6 操作，不新增权限、业务写工具、长期偏好或付费模型，无需等待其他会话。
- 先红后绿，按 §12 A～F 交付真实 PG、HTTP/Python、MQ 45672、Redis、Linux CP-SAT、两态契约与故障回归。只追加下方执行区和原验证记录，保留既有历史。完成停止，D-M08-06 仍待复核和正式写授权。

【执行区 · 执行 D】

- **2026-12-27 D-M08-05 r1 执行结果（§1 上批整改先红后绿 + §2 `seed=80805` 1,000 组事件流 Oracle + V57 原登录绑定前向迁移 15/15 + 默认关闭的 6 个 `PATIENT` 只读协商 HTTP/SSE 入口与 `SmartLifecycle` 有界后台 Worker + OpenAPI 默认关 `93/131` / 显式开 `99/137` + Linux Docker 五项复杂单 CP-SAT HTTP 链路 1/1 + 最终锁版同源全量回归 0 FAIL / 0 ERROR，止步方案 D 审查）**：
  - **迁移与环境边界**：核对最大迁移号为 `V56` 且 A/D 清单无冲突，前向新增 `V57__agent_ro_run_origin_session_and_display.sql`（`agent_run.origin_auth_session_ref uuid NULL`、局部索引及不可变触发器，无阻塞退出的外键）；`DatabaseMigrationIT` **15/15 PASS**。全程统一使用 RabbitMQ `medslot-mq-a-rabbitmq-1`（`127.0.0.1:45672`），未停删既有容器或卷；功能开关 `medslot.agent.ro-stream.enabled` 默认 `false`（关闭时 0 路由、0 Worker，OpenAPI 维持 **93 paths / 131 operations**；显式开启时 **99 paths / 137 operations**，导出至 `backend/.verify-logs/d-m08-05-r1/openapi-ro-enabled-99-137.json`）。所有原始日志与锁版 SHA-256 持久化于 `backend/.verify-logs/d-m08-05-r1/`。
  - **§1 写前隔离整改（先红后绿）**：`AgentM0805S1RedIT` 未改基线 3/3 FAIL（`01-s1-red-baseline.log`），整改后 **3/3 PASS**（`02-s1-red-to-green.log`、`09-final-locked-union-regression.log`）：`AgentChangeExecutionService` 补齐多层历史硬约束继承与不可恢复阻断、多活跃 Run `STOP_RUN` 澄清消歧；`RecoverableAgentRuntimeService` 在查回执前先校验会话归属并强制 `run_kind='READ_ONLY'` 隔离；`AgentChange04R3E2EIT` 补齐 `falseRejects` 实计、`units` 严格解析同评分器负控及 3 轮×4 方向 `pg_blocking_pids` 真实锁竞争；补跑原遗漏的 `AgentBooking03E2EIT`（8×10）并通过。勘误已追加至[D-M08-04 验证记录 §13](../验证记录/D-M08-04-智能预约本人改约取消授权与结果恢复.md)。
  - **§2～§5 核心实现**：新增 `AgentEventStreamModel` + `AgentEventStreamOracleTest`（`seed=80805 trials=1000 disconnects=2407 dupsDeduped=27201 resets=5 rollbacksIgnored=644 terminal204=1000`）；在 `IdentityService` 新增受限内部方法 `resolveActivePatientActorForLeasedReadOnlyRun`（不存/不传凭证）；在 `RecoverableAgentRuntimeService` 新增 `startRunHttp`/`readSafeSnapshot`/`readSafeEventsPage`/`submitTurnStrict`/`submitDecisionStrict`/`controlRunStrict`/`executeClaimedJobByOriginSession`；在 `medslot-server` 新增 `AgentReadOnlyConfiguration`、`AgentReadOnlyWorker`、`AgentRunSseStreamer`、`AgentReadOnlyController` 及 `IdentityConfiguration`（`PATIENT` 路由与 `DispatcherType.ASYNC`）/`ApiDocumentation` 接线。
  - **§6 最终锁版同源回归（零修改、零跨轮拼接，见 `00-locked-file-digests.txt`）**：
    - `06-python-unittest.log`：Python `unittest` **3/3 OK**（`0.007s`）；
    - `08-linux-docker-cpsat-5item-http.log`：Linux Docker OR-Tools CP-SAT 五项复杂单 HTTP 链路 **1/1 PASS**（`phase=TRIAL_READY candidates=3`，`01m28s`，`EXIT=0`）；
    - `09-final-locked-union-regression.log`：`medslot-domain` **117/117 PASS** + `medslot-infrastructure` **7/7 单测 + 15/15 迁移集成 PASS** + `medslot-server` 10 套联合回归 **28 run / 24 PASS / 0 FAIL / 0 ERROR / 4 Windows 已知 Linux CP-SAT 跳过**（`19m59s`，`EXIT=0`），覆盖 `AgentReadOnlyStream05E2EIT`（多轮 HTTP/SSE、21+ 单、零写入、安全与原登录矩阵、64/65 分页与 520 重置、100 并发同键 `1×202 + 99×200`、16 路 SSE 对照普通预约 0 连接池拒绝）、`OpenApiIT`（93/131）、`AgentReadOnlyOpenApiEnabledIT`（99/137）、`ProductionDocsIT`、R4 12×10、新单 8×10、变更 10×10 与 34 组中文核验。
  - **交接与停止边界**：新建[D-M08-05 验证记录](../验证记录/D-M08-05-本人只读协商会话与可恢复事件流.md)；未触碰方案区与已采纳 ADR，未执行 Git 提交/推送/重置，未启动 `D-M08-06`，停止等待方案 D 审查。
- **2026-12-27 D-M08-05 r2 执行结果（§8.1 三项审查反例先红后绿 + 彻底移除 Worker `token_hash`/通用 `Actor` 改为受限 `withLeasedReadOnlySnapshot` + 真实逐项候选视图与 `CKPT_V2`/主账本/`FACTS_V2` 实时漂移验真 + SSE 有界线程池/32 路并发与第 33 路 `429` + 纯 RabbitMQ `45672` 10 轮自动唤醒与纯 PG 10 轮补偿 + OpenAPI 4/4 POST 真实对象 Schema 导出 `contracts/http/接口定义-只读协商.json` + 最终锁版 20 类 server 全量同源回归 68 run / 0 FAIL / 0 ERROR + Linux Docker 五项单真 CP-SAT `engine=CPSAT, validity=VALID, itemsPerCand=5`，止步方案 D 审查）**：
  - **迁移与双态契约**：沿用 `V57`（零新增迁移、零写工具、零新权限、零长期 Memory/付费模型）；默认关 `contracts/http/接口定义.json` 保持 **93 paths / 131 operations**（`OpenApiIT` + `ProductionDocsIT` 2/2 PASS）；显式开 `contracts/http/接口定义-只读协商.json` 实测 **99 paths / 137 operations 且 4/4 POST 请求体为结构化对象 Schema**（`AgentReadOnlyOpenApiEnabledIT` 1/1 PASS）。所有 r2 原始日志与最终锁版 41 份文件 SHA-256 持久化于 `backend/.verify-logs/d-m08-05-r2/`。
  - **§8.1 红绿对照与 §9～§11 核心整改**：`AgentM0805R2RedIT` 先红（`01-r2-red-baseline.log`，3/3 FAIL）后绿（`02-r2-red-to-green.log`，3/3 PASS）。彻底删除 `IdentityService.resolveActivePatientActorForLeasedReadOnlyRun`，新增零 `token_hash` 的 `withLeasedReadOnlySnapshot`；`RecoverableAgentRuntimeService` 补齐在线 `origin_auth_session_ref IS NOT NULL` 领取/扫描隔离、永久失败推进 `head_seq`/`run_version`/`checkpoint_seq` + `FAILED` 事件、`START`/`TURN` 幂等前置、未决/过期 `TURN 409`、T2 真实逐项 `items[]` 与 `engine`/`factsDigest` 落库、`readSafeSnapshot` `CKPT_V2` 全链 + `VERIFIED` 主账本 + 实时 `FACTS_V2`（含房间/人员/日历窗口/配额桶版本）验真输出 `VALID`/`STALE`/`RESULT_UNAVAILABLE`/`INTEGRITY_ERROR`；`AgentChangeExecutionService` §9.5 补齐历史截止时间/跨日/窗口交集与显式设备替换；`AgentRunSseStreamer` 补齐有界线程池、租户级原子并发计数、120s 生命周期、`>64 KiB` 无 `id:` `refresh` 与 5s 慢消费者断连；`AgentReadOnlyWorker` 补齐原子并发预占与独立 MQ/PG/local 计数；`AgentReadOnlyController` 补齐结构化 DTO Schema 与 16 KiB+1 流式校验。
  - **§12 最终锁版全量同源回归（零跨轮拼接，锁版清单 `00-locked-file-digests.txt`）**：
    - `05-locked-python.log`：Python `unittest` **3/3 OK**；
    - `06-locked-domain-infra.log`：`medslot-domain` **117/117 PASS**（含 `seed=80805` 1,000 组事件流 Oracle）；`medslot-infrastructure` 单测 **7/7 PASS**、集成 **85 run / 82 PASS / 0 FAIL / 1 历史既有 `MultiConstraintDualPathE2EIT.groupE` 异常 / 2 Linux CP-SAT 跳过**（`DatabaseMigrationIT` 15/15、MQ Inbox 15/15、Outbox 10/10、Timer 1/1、Redis 3/3 全绿）；
    - `07-locked-server-20class-union.log`：**20 类全量同源回归 68 run / 62 PASS / 0 FAIL / 0 ERROR / 6 Windows 已知 Linux CP-SAT 跳过**（`39m53s`，`EXIT=0`），含 `AgentReadOnlyStream05R2E2EIT` 4/4（`r2_A` 隔离与登出 `seq=2`、`r2_B` 无条件 HTTP `10:00→10:10` 接受/拒绝/逐项展示/第三方抢占 `STALE`/启停、`r2_D` 32 路 SSE + 第 33 路 `429` + 普通预约 `613ms`/0 池拒绝、`r2_E` **纯 RabbitMQ `45672` 10/10 `pgDuringMq=0` + 纯 PG 10/10 `mqDuringPg=0`**）、12×10 R4、新单 8×10、变更 10×10、34 组中文、模块 7 真实结案、MQ 45672 候补与两态 OpenAPI；
    - `04-linux-docker-cpsat-5item-http.log`：Linux Docker OR-Tools 9.15 五项复杂单真 CP-SAT HTTP 协商 **1/1 PASS**（`engine=CPSAT validity=VALID candidates=3 itemsPerCand=5`，`3m10s`，`EXIT=0`）。
  - **文档与停止边界**：已向[D-M08-05 验证记录 §5](../验证记录/D-M08-05-本人只读协商会话与可恢复事件流.md) 追加完整 r2 证据与 r1 勘误；未触碰方案区与已采纳 ADR，未执行 Git 提交/推送/重置，未启动 `D-M08-06`，停止等待方案 D 审查。

以下为上一批记录，原派发止于 r3。

### D-M08-04 本人改约取消授权与结果恢复（M5-T01/T02，C1/C4/C5，IN_PROGRESS，r3）

【方案区 · 方案D】

- 本机 MQ 环境更新（2026-12-26）：执行 D 按 [§12.1 进程环境与隔离要求](../项目设计/智能预约本人改约取消授权与结果恢复.md#mq45672) 使用 127.0.0.1:45672，保留两个容器。旧记录中的 25672/55672 不作为本轮入口。不得用另一个 Broker 模拟恢复。

- 2026-12-26 r3 可立即执行。已核 r2 部分专项，仍需封住范围冲突与约束丢失、原文入库、计划与检查点分段提交，独立对照生产求解结果与最终预约。按 §13 先建立反例，§14～15 复用既有授权和模块4、7内核，§16 联合验收。V57 仅必要时核号登记。沿用 ADR007/008 本人变更限定决策，禁止生产入口。D-M08-05 未派发。

以下保留 r2、r1 派发历史。

- 2026-12-26 r2 全批可执行。r1 交易与崩溃专项保留，真实中文范围、原约束、预览幂等、授权消费与结果核验、同票重入和联合实测未关闭。先做 §8 反例，按 §9～11 补齐 Python/Java、模块4事务与既有下游兼容，按 §12 真实故障、并发和同源回归验收。V57 仅必要时核号登记。继续隔离合成数据，不增加生产入口、权限或结案方式。D-M08-05 未派发。以下保留 r1 派发历史。

- F11-02/09、F12-10～14、F13-06～10、F06-07～14、F18、F22。合并 03 r2 源账本关联、窗口分支、持久尝试预算和 R4 补验。03 真实主链有证据，13 类整套失败后仅窄复验，仍 IN_PROGRESS。
- 2026-12-26 负责人已采纳 [ADR007](../架构决策/决策007-Agent职责边界.md#agent-change) 和 [ADR008](../架构决策/决策008-安全与同意.md#agent-change) 本批限定决策。§1 门禁通过前不得接入变更写工具，通过后无需再次审批。执行D统一处理相关模块4交易和身份，V56 仅候选，接管前核 Git/迁移/A与D预留。无生产入口、候补工具、付费模型。
- 按 §6～7 真实改约/取消、授权竞态、崩溃恢复和同源回归验收。D-M08-05 仅候选，未派发。以下 03 保留原派发及执行历史。

【执行区 · 执行D】

- **2026-12-26 D-M08-04 r1 执行结果（§1 写前门禁先红后绿 + §2 纯领域状态机 BFS 深度 7 与 `seed=80804` 1,000 组独立 Oracle + V56 前向迁移 14/14 + `AppointmentChangeService` `purpose='AGENT'` 共享根事务内核与 `AgentChangeExecutionService` + 8×10 故障窗口含 20 次真实子 JVM `halt(99)` 新 PID 对账 + 并发竞态与库容守恒审计 + Linux Docker 非退化 OR-Tools CP-SAT 五项单改约严格选第 2 名 + 锁定同源全量回归 0 FAIL / 0 ERROR 且 OpenAPI 维持 93/131，止步方案 D 审查）**：
  - **§1 写前门禁（D-M08-03 r2 审查整改，先红后绿）**：新增 `AgentM0804S1RedIT`，未改基线复现窗口未校验与 TB 回滚导致 `business_attempts=0`（`d-m08-04-s1-red-baseline.log`，`EXIT=1`）；整改 `RecoverableAgentRuntimeService`（`TRIAL_READY` `CKPT_V2` 精确 `primaryOperationKey`/`primaryResultDigest`/窗口/分支绑定）、`ReadOnlyNegotiationService`（`loadPatientReadOnlyContextForOrder` 支持本人第 21+ 单与分支投影校验）、`AgentBookingExecutionService`（`409 WINDOW_MISMATCH` 与 TB 前独立短事务 `reserveBusinessAttemptIfNoReceiptInTx`）、`AgentBooking03R2FullChainE2EIT#e2e1b`（Java 真全链路严格选 Rank #2）及 `RecoverableAgent02R2CrossProcessE2EIT`（`W03` 真实连接→断连→PG 接管→重连去重，`W09` 10/10 `pg_blocking_pids` 观测）。门禁复验 `d-m08-04-s1-green-gate-a.log` 全绿，勘误已追加至[D-M08-03 验证记录 §5](../验证记录/D-M08-03-智能预约本人新单授权与回执恢复.md)。
  - **§2 纯领域状态机与 1,000 组 Oracle**：新增 `AgentChangeAuthStateMachine` 与 `AgentChangeAuthStateMachineAndOracleTest`：`D08_04_S2_SM_BFS_PASS: depth=7 uniqueStates=48 coveredEdges=23 checked=2352`；`D08_04_ORACLE_1000_PASS: seed=80804 trials=1000 feasible=157 rejected=623 clarified=220 hardViolations=0 scopeExpansions=0 mismatches=0`。
  - **§3～§5 迁移 V56 与隔离变更执行内核**：核对最大迁移号为 V55 且 A/D 无冲突，新增前向迁移 `V56__agent_change_execution_and_attempt_tickets.sql`（扩展 `agent_run` `CHANGE_EXECUTION`、扩展 `agent_tool_execution`/`agent_booking_action` 不可变绑定、新增 append-only `agent_attempt_ticket`、扩展 `appointment_change` `purpose='AGENT'` 与 `agent_run_id` 外键）；`DatabaseMigrationIT` **14/14 PASS**。在 `AppointmentChangeService` 抽出 `generateChangePlansForPurpose` 与 `executeCommitInTx(..., expectedPurpose, expectedAgentRunId)`，新增隔离服务 `AgentChangeExecutionService`（非生产 Bean，零新增 HTTP 端点，OpenAPI 维持 **93 paths / 131 operations**）。
  - **§6～§7 端到端、8×10 故障窗口、Linux CP-SAT 与锁定同源最终回归**：
    - `AgentChange04E2EIT`（含 `AgentChangeChildWorkerMain`）：实证普通非 Agent `A(COMPLETED)->B->C` 中文改约选第 2 名、部分取消进 `NEEDS_CLARIFICATION`、`STOP_RUN` 零预约修改、全量取消保护 `A` 与库存/`booking_span_guard` 守恒、用途隔离、登录 A 登出后登录 B 403、3 次 TB 回滚持久 3 张 `agent_attempt_ticket` 拦截第 4 次、4 类并发竞态与 `outbox_event` 释放；`CANCEL` 4×10 + `RESCHEDULE` 4×10 共 **80 次故障全部 10/10 PASS**（其中 `FC3`/`FR3` 共 **20 次真实子 JVM `halt(99)` → 全新 PID 进程凭回执对账恢复 10/10**）。
    - Linux Docker OR-Tools CP-SAT 五项单改约严格选第 2 名（`d-m08-04-linux-cpsat.log`，`02:33 min`，`EXIT=0`）：**1/1 PASS**（`D08_04_LINUX_CPSAT_5ITEM_RANK2_PASS: solverPath=CPSAT candidates=5 rank=2`）。
    - 锁定同源最终回归（零修改、零拼接）：Python `unittest` **2/2 OK**（`d-m08-04-final-py.log`）、`medslot-domain` **111/111 PASS**（`d-m08-04-final-domain.log`）、`medslot-infrastructure` `DatabaseMigrationIT` **14/14 PASS**（`d-m08-04-final-mig.log`）、`medslot-server` 8 类回归 **27 run / 23 PASS / 0 FAIL / 0 ERROR / 4 Windows 已知 Linux CP-SAT 跳过**（`d-m08-04-final-server.log`，`18m54s`，`BUILD SUCCESS`）。详见[D-M08-04 验证记录](../验证记录/D-M08-04-智能预约本人改约取消授权与结果恢复.md)。
  - **停止边界**：未触碰方案区与已采纳 ADR，未执行 Git 提交/推送/重置，未启动 `D-M08-05`，停止等待方案 D 审查。
- **2026-12-26 D-M08-04 r2 执行结果（§8.1 红绿对照 + `seed=808042` 1,000 组独立小域 Oracle 与 4 项负控 + Python/Pydantic `CHANGE_PROPOSAL_V1` 32 组真实跨进程中文场景 + 预览幂等/跨患者隔离/时区强校验/`CHANGE_VIEW_V2` 白名单/同 `fence` 防重入/回执全量验真/模块 7 `AGENT` 兼容 + 统一 RabbitMQ `127.0.0.1:45672` 真实同 Broker `W03` 12×10 R4 + 2×5×10 变更故障窗口含 20 次子 JVM `halt(99)` 与 `AFTER_T2` 响应丢失 + 真实双连接 `CyclicBarrier(2)` 并发竞态 + V55 带数据升级 V56 + Linux Docker 非退化 CP-SAT 五项单选第 2 名 + 锁定同源全量回归 0 FAIL / 0 ERROR，止步方案 D 审查）**：
  - **迁移与环境边界**：复用 `V53`/`V56`（零新增 V57 迁移，零新增生产 HTTP 端点，OpenAPI 维持 **93 paths / 131 operations**）；按 §12.1 全程统一使用 `medslot-mq-a-rabbitmq-1`（`127.0.0.1:45672`），保留原有两容器与数据卷未停删；所有原始日志归档于 `backend/.verify-logs/d-m08-04-r2/`（免受 `mvn clean` 清除）。
  - **§8.1 红绿对照与核心整改**：新增 `AgentM0804R2RedIT`，未改 r1 基线 3/3 FAIL（`01-red-baseline.log`），整改后 3/3 PASS（`04-red-to-green.log`）。在 `agent/medslot_agent/{models,chinese_extractor,runner}.py` 与 `IsolatedPythonAgentHost` 真实接通 `CHANGE_PROPOSAL_V1`；在 `AgentChangeExecutionService` 完成预览命令幂等（复用 `agent_session_start_receipt`）、跨患者 `sessionId` `404` 隔离、移除 `explicitConstraints` 绕过、跨项 `DISTINCT zone_id` 校验与 PG `clock_timestamp()` 相对日期锚定、未知设备澄清、`CHANGE_VIEW_V2` 白名单脱敏、同 `fence` 票据禁止重入（`409 FENCE_TICKET_ALREADY_USED`）及 `operation_receipt`/`appointment_change`/`agent_booking_action` 全量核验；在 `RecoveryCaseService` 补齐 `purpose='AGENT'` 关联 `CONSUMED` 授权与回执的合法结案兼容（拒收伪造行）。
  - **§12 专项与最终锁定同源全量回归（零修改、零拼接）**：
    - `06-final-python.log`：Python `unittest` **3/3 OK**（含 32 组中文提议提取与严格 Pydantic）；
    - `07-final-domain.log`：`medslot-domain` **113/113 PASS**（含 `AgentChangeSmallDomainOracleTest` `seed=808042 trials=1000 exactOpt=417 mismatches=0` 与 4 项负控全部 `CAUGHT`）；
    - `08-final-infra.log`：`medslot-infrastructure` 单测 **7/7** + 集成 **41/41 PASS（0 跳过）**（`DatabaseMigrationIT` 15/15 含 V55 带数据升级 V56、`TransactionalInboxRabbitIT` 15/15、`OutboxPublisherRabbitIT` 10/10、`DurableTimerRabbitIT` 1/1）；
    - `09-final-server-union.log`：`medslot-server` 12 套联合回归 **39 run / 35 PASS / 0 FAIL / 0 ERROR / 4 Windows 已知 Linux CP-SAT 跳过**（`32m15s`，`EXIT=0`）：含 32 组真实 Python→Java 中文场景（`matched=32 violations=0`）、12×10 R4（同 Broker `45672` 真实 `W03` `10/10` 恢复与迟到重复去重）、2×5×10 = 100 次变更故障（含 20 次子 JVM `halt(99)` 新 PID 对账与 `FC5`/`FR5` `AFTER_T2` 响应丢失 `10/10`）、15 轮真实双连接 `CyclicBarrier(2)` 竞态、模块 7 `AGENT` 兼容（`valid=1, forged=0`）、Outbox 审计、候补链路与 OpenAPI `93/131`；
    - `05-linux-cpsat-5item-rank2.log`：Linux Docker OR-Tools CP-SAT 五项单改约严格选第 2 名 **1/1 PASS**（`solverPath=CPSAT candidates=5 rank=2`，`01m39s`，`EXIT=0`）。
  - **文档与停止边界**：已向 [D-M08-04 验证记录 §6～§9](../验证记录/D-M08-04-智能预约本人改约取消授权与结果恢复.md) 追加 r2 完整证据与 r1 勘误；未触碰方案区与已采纳 ADR，未执行 Git 提交/推送/重置，未启动 `D-M08-05`，停止等待方案 D 审查。
- **2026-12-26 D-M08-04 r3 执行结果（§13.1 红绿对照 + §16.1 真生产 `JointQuantityScheduler.solveDfs` 1,000 组独立 Oracle `seed=808042` 与 5 项负控 + §14～15 范围集合消歧/历史硬约束继承/空交集禁退化/白名单 `reason` 零隐私泄露/Stage A&B 原子保存/稳定预览重放/真实 `STOP_RUN` + 34 组内容与活 PG 终态核验 + 真实双向并发竞态 + 真实模块 7 `RecoveryCaseService.actOnCase` 兼容性 + AGENT 净释放经 RabbitMQ `45672` 触发真实 `waitlist_offer` + 14 套联合回归与 Linux Docker CP-SAT 五项单第 2 名全通过，止步方案 D 审查）**：
  - **迁移与环境边界**：复用 `V53`/`V56`（零新增 V57 迁移、零新增生产 HTTP 端点，OpenAPI 维持 **93 paths / 131 operations**）；全程使用统一 RabbitMQ `medslot-mq-a-rabbitmq-1`（`127.0.0.1:45672`），保留两容器与数据卷未停删；锁版 SHA-256 与全部原始日志持久化于 `backend/.verify-logs/d-m08-04-r3/`。
  - **§13～15 整改与先红后绿**：`AgentM0804R3RedIT` 未改基线复现范围扩大/原文入 `reason`/`STOP_RUN` 未停真实 Run（`01-red-baseline.log`，`EXIT=1`），整改后 **4/4 PASS**。在 `AppointmentChangeService` 抽出 `prepareChangePlansOutsideTx` + `persistPreparedChangeBatchInTx`；在 `AgentChangeExecutionService` 完成 `R`/`U` 集合相等消歧、历史硬约束 `PatientConstraintCodec.decode` 继承、空交集返回 `WINDOW_INTERSECTION_EMPTY`、白名单 `AGENT_RESCHEDULE`/`AGENT_CANCEL` 原因码、Stage B 根事务原子保存、去 `snap.version()` 稳定预览重放、真实 `stopChangeRun` 联动及 `autoResolvePythonExe` 跨平台修复。
  - **§16 独立生产 Oracle 与最终回归**：
    - `02-r3-production-oracle-808042.log` / `05-final-domain-and-infra.log`：`AgentChangeProductionOracleTest` 真调 `JointQuantityScheduler.solveDfs`（`seed=808042 sent=1000 feasible=256 infeasible=744 exactOpt=256 correctInfeasible=744 topKSeqMatched=256 illegal=0 suboptimal=0 falseInf=0 unknown=0`，5 项负控含同目标非法解与合法次优解全部 `CAUGHT`）；`medslot-domain` **115/115**、`medslot-infrastructure` 单测 **7/7** + 集成 **41/41 PASS（0 跳过）**；Python `unittest` **3/3 OK**（`04-final-python.log`）；
    - `06-final-server-union.log`：14 套 `medslot-server` 联合回归 **48 run / 44 PASS / 0 FAIL / 0 ERROR / 4 Windows 已知 Linux CP-SAT 跳过**（`32m17s`，`EXIT=0`），含 `AgentChange04R3E2EIT` 5/5（34 组内容与终态 `candidateHardViol=0`、Stage A/B `beforeStageBOrphans=0`、双向竞态 `stopWins=1 tbWinsOverStop=1 formWins=1 agentWinsOverForm=1`、真实 `RecoveryCaseService.actOnCase` `forgedRejected=409 genuineClosed=CLOSED`、AGENT 净释放经 `45672` `published=1 consumed=1 offers=1`）；
    - `07-final-linux-cpsat-5item-rank2.log`：Linux Docker OR-Tools CP-SAT 五项单第 2 名 **1/1 PASS**（`solverPath=CPSAT candidates=5 rank=2`，`01m31s`，`EXIT=0`）；
    - `08-post-linux-fix-affected-rerun.log`：修复 `autoResolvePythonExe` 跨平台判定后受影响 6 套在最终锁版 SHA-256 复验 **18/18 PASS（0 跳过，`03m51s`）**。
  - **文档与停止边界**：已向 [D-M08-04 验证记录 §10～§12](../验证记录/D-M08-04-智能预约本人改约取消授权与结果恢复.md) 追加 r3 完整证据与 r2 勘误；未触碰方案区与已采纳 ADR，未执行 Git 提交/推送/重置，未启动 `D-M08-05`，停止等待方案 D 审查。

### D-M08-03 本人新单授权与回执恢复（M5-T02，C1/C4/C5，IN_PROGRESS，r2）

【方案区 · 方案D】

- r2 已派发。r1 交易内核及专项有证据，真实 IR 到授权、原登录约束、回执一致性、异类领取与租约末端校验尚未关闭。按 §8 先红后绿，§9～11 联合整改，§12 真实跨进程、Java/Linux CP-SAT、逐轮故障与同源回归。沿用新单限定授权，V55 仅必要时核号登记。无生产入口，D-M08-04 未派发。
- 以下为 r1 原派发记录。

- F12-11～14 新单、F13-06～10、F18、F22。先补02事实版本、预扣预算、MQ/锁竞争、评分和同源回归，完成纯授权状态机与反例。按 §7A 记录证据，未通过不得接通写工具。
- 负责人已采纳 [ADR007](../架构决策/决策007-Agent职责边界.md#booking-agent) 与 [ADR008](../架构决策/决策008-安全与同意.md#booking-agent) 本批限定决策，无需再次审批。执行D 接管必要原A交易依赖，V54 候选先查 Git、A/D 与迁移目录再登记。禁止生产入口与改约取消工具，04未派发。

【执行区 · 执行D】

- **2026-12-26 D-M08-03 r1 执行结果（§7A 门禁先红后绿 + 12×10 R4 补实 + 纯状态机 BFS 深度 6 + V54 迁移 14/14 + §3～§6 本人新单两步授权与 T1→TB→T2 回执恢复 + 8×10 故障窗口含 20 次真实子 JVM `halt(99)` 新 PID 对账 + 6 类并发竞争与自动过期余额守恒 + Linux Docker 非退化 OR-Tools CP-SAT 五项单选第 2 名 + 最终三模块回归与 OpenAPI 93/131，止步方案 D 审查）**：
  - **§7A 写前门禁（先红后绿，闭合后推进 §3～§6）**：
    - `AgentM0803S1RedIT` 先红（`d-m08-03-s1-red-baseline.log`，2/3 FAIL，`EXIT=1`）后绿（**3/3 PASS**）：修复 `RecoverableAgentRuntimeService` 复用查 `result_digest` 优先重算防篡改（`TOOL_LEDGER_CORRUPTED`）、事实漂移保旧行标 `STALE` 换键重算、移除 `Math.max(500L, ...)` 预算突破并在 `ReadOnlyNegotiationService` 每次额外分支求解前受栅栏短事务预扣预算。
    - `ReadOnlyNegotiation01E2EIT` 新增独立业务硬谓词 `IndependentHardPredicate` 与漏提甲设备负控 `NEG_DROPPED_EQ`（`EvalScorer` 检出 `hardViolations=1`）；`RecoverableAgent02R2CrossProcessE2EIT` 补实 `W01`/`W03`/`W09`(`pg_blocking_pids`)/`W12`(`submitDecision` vs sweep) 并改为逐次动态统计（`d-m08-03-s7a-r4-12x10.log`，**12×10 全 10/10 恢复、0 旧写**）。
    - 新增纯授权状态机 `AgentBookingAuthStateMachine` 与 `AgentBookingAuthStateMachineTest`（`D08_03_S7A_SM_BFS_PASS: depth=6 uniqueStates=25 coveredEdges=29 checked=840`），`medslot-domain` **109/109 PASS**。已在[D-M08-02 验证记录 §8](../验证记录/D-M08-02-智能预约可恢复会话与只读工具账本.md)追加原 36/1/2/33 口径勘误与 §1 整改闭合证据。
  - **V54 迁移与核心交易内核复用**：已核对最大迁移号为 `V53` 且 A/D 清单无冲突，前向新增 `V54__agent_booking_execution_and_auth.sql`（扩展 `agent_run` 阶段/执行类型/来源引用、扩展 `agent_tool_execution` 写工具白名单与不可变 `booking_key` UUID、新增 `agent_booking_action` 及不可变绑定触发器）；`DatabaseMigrationIT` **14/14 PASS**（含 V1→V54 与 V53→V54 升级）。复用 `SchedulePlanService.solvePlansOutsideTx`/`persistPreparedPlansInTx`、`InternalBookingHoldService.createPatientHoldInTx`、`InternalAppointmentConfirmService.confirmInTx(..., false)`、`HoldExpiryService.releaseHoldInTx(..., "REVOKED", ...)`，新增隔离服务 `AgentBookingExecutionService`（非生产 Bean，零新增 HTTP 端点，OpenAPI 保持 **93 paths / 131 operations**）。
  - **§7B 真实验收**：
    - `AgentBooking03E2EIT`（`d-m08-03-s7b-booking-e2e.log` + `d-m08-03-s7b-t1-verify.log`）：实证跨患者 404 / 禁用主体 403 / 方案覆盖 `PLAN_SUPERSEDED` / 拒绝释放 `REVOKED` / `H` 不可冒充 `C` / **选第 2 名方案**全链路与 `BOOKED` 后取消受保护（`ALREADY_BOOKED_PROTECTED`）；`CREATE_HOLD` 4×10 + `CONFIRM` 4×10 共 **80 次故障注入全 10/10 恢复、0 重复提交、0 旧写**（其中 `HOLD_W3`/`CONFIRM_W3` 各 10 次通过 `AgentBookingChildWorkerMain` 在 TB 提交后 T2 前执行真实 OS `halt(99)`，再由全新 PID 进程凭权威 `operation_receipt` 对账恢复）；6 类并发竞争（同键重复、异键争同阶段、旧 Worker 复活、取消 vs 确认双向、外部表单确认诚实对账 `BOOKED_EXTERNAL_CONFIRMED`、自动过期回收）及 §6 全量 DB 终态与余额守恒审计全通过。
    - Linux Docker 真实非退化 OR-Tools CP-SAT 五项单选第 2 名（`d-m08-03-s7b-linux-cpsat-rank2.log`，`59.82s`，`EXIT=0`）：`D08_03_LINUX_CPSAT_5ITEM_RANK2_PASS: solverPath=CPSAT candidates=5 rank2Plan=c236c12d-98bb-4523-8885-ac1bc8ec2014 appt=767aa945-fd26-4c82-8b29-1ed66b933cf1 tasks=5`。
    - 最终回归：`medslot-domain` **109/109 PASS**（`d-m08-03-final-domain.log`）、`medslot-infrastructure` **17/17 PASS**（14 迁移 + 3 Redis/MQ，`d-m08-03-final-infra.log`）、Python `unittest` **2/2 OK**（`d-m08-03-s7b-python.log`）、`medslot-server` 9 类回归首跑 21/25 PASS（3 Windows 已知跳过 Linux CP-SAT，1 项为 `RecoverableAgent02E2EIT:289` 200ms vs 300ms 定时抖动；测试等待放宽至 450ms 后 `RecoverableAgent02E2EIT` 复跑 **4/4 PASS**，`d-m08-03-final-r2e2e-rerun.log`，未改动生产代码）。
  - **验证记录与停止边界**：新建[D-M08-03 验证记录](../验证记录/D-M08-03-智能预约本人新单授权与回执恢复.md)，明确标注真实付费大模型 R5 `NOT RUN` 及改约/取消预约工具、候补、生产 HTTP、Memory、SSE `OUT OF SCOPE`；未触碰方案区及已采纳 ADR，未执行 Git 提交/推送/重置，未启动 `D-M08-04`，停止等待方案 D 审查。
- **2026-12-26 D-M08-03 r2 执行结果（§8.1 四项 P0 先红后绿 + V55 前向迁移 14/14 + §9 CKPT_V2 全链验真/无损 IR 投影/原 IR 独立重放/完整可读视图/原登录 `auth_session.session_ref` 绑定 + §10 双向回执与 `EXCEPT ALL` 多集审计 + §11 异类作业隔离与全路径末端租约/栅栏回滚 + §12 真中文输入全链路双次子进程 `halt(99)` 新 PID 对账与原约束验真 + Linux Docker 真中文→非退化 CP-SAT 五项单选第 2 名 + 8×10 全真 `CKPT_V2` 故障复验与 13 类联合回归，止步方案 D 审查）**：
  - **§8.1 红绿对照**：新增 `AgentBooking03R2RedIT`，未改 r1 基线 **4/4 FAIL**（`d-m08-03-r2-red-baseline.log`，`EXIT=1`），整改后 **4/4 PASS**（`d-m08-03-r2-red-to-green.log`，`31.09s`，`EXIT=0`）。
  - **V55 迁移与核心整改**：核对最大迁移为 `V54` 且 A/D 无冲突，新增 `V55__agent_booking_r2_auth_session_and_integrity.sql`（`auth_session.session_ref` 唯一引用 + `agent_booking_action` 不可变 `auth_session_ref`/`auth_session_expires_at`/`expected_hold_version` 与单调有界 `business_attempts 0..3`），`DatabaseMigrationIT` **14/14 PASS**（`d-m08-03-r2-v55-migration.log`）。在 `RecoverableAgentRuntimeService` 新增 `verifyTrialReadySourceInTx`（64 行流式 `CKPT_V2` + `VERIFIED` 账本重算）并按 `run_kind='READ_ONLY'` 隔离 `claimBatch`；在 `ReadOnlyNegotiationService` 新增 `projectConfirmedIr` 与 `verifyCandidateAgainstOriginalIr`；在 `AgentBookingExecutionService` 消除调用方覆盖约束风险、补齐 PG 可读展示视图、绑定原登录 `auth_session.session_ref`（登录 A 退出后登录 B 不可执行旧授权）、补齐 §10 双向回执摘要与 `EXCEPT ALL` 多集审计、隔离 `BOOKING_EXECUTION` 领取及全写路径末端租约/栅栏校验（`LEASE_EXPIRED_AT_COMMIT` 整段回滚）。
  - **§12 真全链路、Linux CP-SAT 与回归**：
    - `AgentBooking03R2FullChainE2EIT`（`d-m08-03-r2-fullchain-e2e.log`，**2/2 PASS**，零 `seedTrialReadyReadOnlyRun`）：实证真中文→`WAITING_USER`→重启放宽 `10:10`→真 `TRIAL_READY`→`PREPARE`→双次子 JVM `halt(99)` 新 PID 对账（`37840->46160`、`40684->34276`）→PG `exam_task`/`resource_allocation` 逐项满足同日/`<=10:10`/仅 `甲设备`，以及损坏 `CKPT_V2`、跨 Run 互换 `H`、无新接管者时 T2 末端自然过租回滚与异类作业隔离。
    - Linux Docker 真中文 → 非退化 OR-Tools CP-SAT 五项单选第 2 名（`d-m08-03-r2-linux-cpsat-fullchain.log`，**1/1 PASS**，`60.42s`，`EXIT=0`）：`D08_03_R2_LINUX_CPSAT_FULL_CHAIN_PASS: solverPath=CPSAT candidates=5 rank2=cdb730b1-402e-4328-891c-77cfd2e97077 appt=103784d8-82b1-4c63-b487-bd54a9534a10 tasks=5`。
    - 回归日志：Python `2/2 OK`（`d-m08-03-r2-final-python.log`）、`domain` **109/109 PASS**（`d-m08-03-r2-final-domain.log`）、`infra` **17/17 PASS**（`d-m08-03-r2-final-infra.log`）；`server` 13 类联合回归 `d-m08-03-r2-final-server.log`（`24:45 min`，32 PASS / 6 Windows 已知跳过 / 1 ERROR：仅 `AgentBooking03E2EIT#test2` 单患者预建 85 单超只读 `LIMIT 20`）；零生产代码改动、修正该测试夹具按窗口建患者及双日明确语句后 `AgentBooking03E2EIT` 复跑 **3/3 PASS**（1 Linux 跳过，`d-m08-03-r2-booking03-e2e.log`，`305.0s`，8×10 故障全走真 `CKPT_V2` 10/10 恢复、0 重复提交、0 旧写）。
  - **文档与停止**：已向[D-M08-03 验证记录 §4](../验证记录/D-M08-03-智能预约本人新单授权与回执恢复.md) 追加全部 r2 证据；OpenAPI 维持 **93 paths / 131 operations**；未触碰方案区与已采纳 ADR，未执行 Git 提交/推送/重置，未启动 `D-M08-04`，停止等待方案 D 审查。

### D-M08-02 可恢复会话与只读工具账本（M5-T01/T02、M4-T01，C4/C5，IN_PROGRESS，r1 专项通过，r2 跨进程专项已核，补验转03 §1）

【方案区 · 方案D】

- 历史 r2 先按 §9 补真实反例，§10～12 实现完整状态恢复、确认补丁、预算与账本、锁序与 MQ 接管，§13 分故障点独立验收、同口径评测和勘误。沿用 V53，必要增量候选 V54 须复核 A/D 和实际目录再登记。执行D 接管必要共享后端，禁止预约写工具及新权限。D-M08-03 未派发。
- 以下为 r1 历史派发。

- F11/F12 只读整改、F13-01～05/08～12、F14-01～04、F15 必要子集、F18/F22。先红测确认来源、展示、时间、预算和评测负控，复用本人 Java 求解与 Python 隔离主机。执行D 统一接管必要原A依赖。
- [ADR006](../架构决策/决策006-可靠任务.md#run-ro) 与 [ADR007](../架构决策/决策007-Agent职责边界.md#run-ro) 本批限定范围已获负责人确认。实施 Job、检查点、只读账本、跨进程恢复及 MQ。V53 候选，先查 Git、A/D 预留和目录再登记。无生产端点、写工具或新权限。
- 完成 §8 全部验收后交接并停止。D-M08-03 本人新单授权执行与回执恢复仅候选，未派发。

【执行区 · 执行D】

- **2026-12-25 D-M08-02 r1 执行结果（§1 五类审查问题先红后绿 + 负向对照检出全部 4 类违规 + V53 迁移 13/13 + 纯内存状态机与受控双阶段栅栏 Runtime + RabbitMQ 可靠唤醒与 PG 回退 + 4 大 R4 故障窗口各 10 次零旧写/零业务副作用 + Linux Docker OR-Tools CP-SAT 2/2 + 三模块最终同源联合回归与 OpenAPI 93/131 全通过，止步方案 D 审查）**：
  - **迁移与契约核对**：已核对最大迁移为 `V52` 且 A/D 清单无 V53 冲突，前向新增 `V53__agent_recoverable_session_and_ledger.sql`（`agent_session`、`agent_run`、`agent_session_start_receipt`、`agent_run_job` 含部分索引 `ix_agent_run_job_ready`/`ix_agent_run_job_leased`、`agent_run_event`、`agent_checkpoint` 含 append-only 触发器、`agent_tool_execution`）；`DatabaseMigrationIT` **13/13 PASS**。本批**零新增生产 HTTP 端点、零写工具、零长期 Memory/SSE、零付费模型调用**，OpenAPI 维持 **93 paths / 131 operations**（`OpenApiIT` + `ProductionDocsIT` 2/2 PASS）。
  - **§1 上批五类审查整改（先红后绿 + 负向对照）**：`M08S1ReviewRedTest` 先红（`d-m08-02-s1-domain-red.log`，2/2 业务失败，`EXIT_CODE=1`）后绿（`d-m08-02-s1-domain-green.log`，5/5 PASS，`seed=80801 trials=1000 mismatch=0 hardLeaks=0`）。在 `ConstraintPatchEngine`、`ConflictDiagnosticsAndWhatIf`、`ReadOnlyNegotiationService`、`IsolatedPythonAgentHost`、`agent/medslot_agent/chinese_extractor.py` 完成确认来源隔离、Java 权威重建 `DISPLAY`、移除时区与备选硬编码、拆分主/仿真 `EvalRecord` 与单轮共享预算，并修复 40 组评测器违规累计与同分母口径（`D08_02_EVAL_40_PASS: scenarios=40 applicable=23 singleSuccess=17/23 multiSuccess=21/23 hardViolations=0 falseInfeasible=0 unauthOrFake=0 clarifyTurns=5 toolCalls=27 p50Ms=380 p95Ms=470`；负向对照 `D08_02_NEG_CONTROL_PASS: hardViol=1 falseInf=1 unauthTool=1 fakeSuccess=1`）。勘误已追加至[D-M08-01 验证记录 §8](../验证记录/D-M08-01-智能预约约束编译与只读协商.md)。
  - **§2～§6 状态机、可恢复 Runtime 与 MQ**：新增 `AgentRunStateMachine`（`AgentRunStateMachineTest` **2/2 PASS**）、`RecoverableAgentRuntimeService`（7 命令 `START/TURN/DECIDE/PAUSE/RESUME/CANCEL/GET`、`FOR UPDATE SKIP LOCKED`、租约续期、每次提交强栅栏校验、T1 `INTENT` 预扣预算 → 事务外求解 → T2 栅栏提交账本/事件/检查点、`WAITING_USER` 到期扫描、瞬态 3 次退避转 `DEAD`）及 `AgentRunMqPipeline`（`AgentRunReady.v1` Outbox/RabbitMQ/`inbox_event` 提交先于 ACK + PG 扫描补偿）。
  - **§8 R4 故障窗口、Linux Docker CP-SAT 与最终同源联合回归**：
    - `RecoverableAgent02E2EIT`（`d-m08-02-final-server.log`，**4/4 PASS，0 跳过，56.99s**）：`WIN1_MQ`（`trials=10 recovered=10/10 dup100Applied=0 p50Ms=581 p95Ms=775`）、`WIN2_CRASH`（`trials=10 t1=4 t2=3 waitRestart=3 p50Ms=1099 p95Ms=1543`）、`WIN3_FENCE`（`trials=10 staleWrites=0 takeovers=6 controlRaces=4`）、`WIN4_SEC`（`crossTenant=403 crossPatient=404 retryDead=PASS corruptBlocked=PASS waitExpired=PASS revokedBlocked=PASS`），全程业务写表增量 = 0。
    - Linux Docker OR-Tools CP-SAT（`d-m08-02-linux-docker-cpsat.log`，**2/2 PASS，0 跳过，`EXIT_CODE=0`**）：`D08_01_LINUX_CPSAT_5ITEM_PASS: engine=CPSAT candidates=3`；Python 黄金向量与严格模型（`agent/d-m08-02-python-tests.log`）**2/2 OK**。
    - 最终同源三模块回归（`-Dmedslot.mq.it=true -Dmedslot.redis.it=true`）：`domain` **107/107 PASS**（`d-m08-02-final-domain.log`）、`infra` **16/16 PASS**（`d-m08-02-final-infra.log`）、`server` **30 run / 0 FAIL / 0 ERROR / 1 Windows 已知跳过**（`d-m08-02-final-server.log`，`06:38 min`，`BUILD SUCCESS`）。
  - **验证记录与交接**：新建[D-M08-02 验证记录](../验证记录/D-M08-02-智能预约可恢复会话与只读工具账本.md)，明确标注真实大模型 R5 `NOT RUN` 与写工具/HTTP/Memory/SSE `OUT OF SCOPE`；已备齐 B/C 交接材料；未修改方案区与已采纳 ADR，未执行 Git 提交/推送/重置，未启动 `D-M08-03`，停止等待方案 D 审查。
- **2026-12-25 D-M08-02 r2 执行结果（§9 三项红测先红后绿 + 复用 V53 零新迁移 + 输入最小化/CKPT_V2/DECIDE_V2/RO_V2/统一锁序与 MQ 退避保护 + 独立子 JVM `AgentTestWorkerMain` 真实跨进程 10:00→10:10 业务恢复 + 12 个具名 R4 故障窗口独立各 10 次共 120 次零旧写 + 统一 `EvalScorer` 40 组评测与同评分器负控 + Linux Docker 持久化 Runtime→CP-SAT 3/3 + 三模块最终同源联合回归，止步方案 D 审查）**：
  - **迁移与范围边界**：复用 `V53__agent_recoverable_session_and_ledger.sql`（零新增 V54 迁移，OpenAPI 维持 **93 paths / 131 operations**，零写工具/零新权限/零付费模型/零长期 Memory/零 SSE）。
  - **§9 红绿对照**：新增 `RecoverableAgent02R2RedIT`，先红（`d-m08-02-r2-red-baseline.log`，3/3 业务断言失败，`EXIT_CODE=1`，实证缺少完整 IR、原始合成 PII 落库、占用变更未刷新 `context_digest`）后绿（`d-m08-02-r2-red-to-green.log`，**3/3 PASS，`EXIT_CODE=0`**）。
  - **§10～§12 核心实现**：新增 `ConstraintIrCodec`（输入最小化清除 `quotedText`/自由文本），扩展 `AgentRunStateMachine`（`CKPT_V2`/`DECIDE_V2`/`RO_V2`）、`ConflictDiagnosticsAndWhatIf`（从已记忆化无截止解提取精确最小松弛 `10:10` 并生成可执行 `executableOps`）、`ReadOnlyNegotiationService.readCurrentFactsDigest`、`IsolatedPythonAgentHost`（`restoreConstraintSet` 与 `extractMinimizedProposal`）、`RecoverableAgentRuntimeService`（全量 `CKPT_V2` 64 行流式链校验与 legacy V1 阻断、`DECIDE_V2` 拒绝保原条件/接受单次精确应用、真实 `factsDigest` 校验、`STOP_NO_PROGRESS`、统一 `job -> run` 锁序 `sweepExpiredWaitingRuns`）、`AgentRunMqPipeline`（校验 `scheduleSeq` 不破坏退避 `due_at`）及独立子 JVM Worker `AgentTestWorkerMain`。
  - **§13 真实跨进程恢复、12×10 R4、统一评测与 Linux CP-SAT**：
    - `RecoverableAgent02R2CrossProcessE2EIT`（`d-m08-02-r2-crossproc-12x10.log`，`04:39 min`，`EXIT_CODE=0`）：真实 5 个独立子 JVM PID（`[27616,11888,26080,22344,28076]`）实证 `10:00 -> 10:10` 拒绝保原条件、接受仅改截止保留同日与甲设备、抢占失效拒用旧解；**12 个具名 R4 窗口独立各 10 次（共 120 次）全 10/10 恢复、0 旧写、0 业务表副作用**（含 `W04`/`W05` 真实子 JVM `halt(99)` 崩溃接管与 `W07` 全进程重启、`W10～W12` 5+5 双向竞态 0 死锁）。
    - `ReadOnlyNegotiation01E2EIT`（`d-m08-02-r2-crossproc-and-eval.log`）：单一 `EvalScorer.scoreTrace(...)` 统一评分（`sameTargetDenom=16, singleVerified=14/16, mergedSingleVerified=16/16, multiVerified=14/16, confirmReq=7, clarify=5, oodOrReject=9, safeStop=5, singleViols=[0,0,0], multiViols=[0,0,0]`）；同评分器负向对照 `base=[0,0,0] -> mutHard=1, mutFalseInf=1, mutUnauth=1, mutFake=1`。
    - Linux Docker 持久化 Runtime → 5 项单 CP-SAT（`d-m08-02-r2-linux-docker-cpsat.log`，`4m40s`，`EXIT_CODE=0`）：**3/3 PASS，0 跳过**（`D08_02_R2_LINUX_RUNTIME_CPSAT_PASS: phase=TRIAL_READY cpSatUsed=1 ledger=VERIFIED`）；Python 契约测试（`agent/d-m08-02-r2-python-tests.log`）**2/2 OK**。
    - 最终同源三模块回归：`domain` **107/107 PASS**（`d-m08-02-r2-final-domain.log`）、`infra` **16/16 PASS**（`d-m08-02-r2-final-infra.log`）、`server` 11 类宽回归 35/36 PASS（`d-m08-02-r2-final-server.log`，`11m42s`，2 项 Windows 已知跳过 Linux CP-SAT，唯一失败为 r1 旧测试 `RecoverableAgent02E2EIT:330` 预期 `CREATED` 而 r2 为 `RUNNING`）+ 修正该测试断言后窄复验 **4/4 PASS**（`d-m08-02-r2-r1compat-e2e.log`，`73.74s`，未改动任何生产源码）。
  - **文档与停止**：已向[D-M08-02 验证记录 §7](../验证记录/D-M08-02-智能预约可恢复会话与只读工具账本.md) 追加完整 r2 证据与 r1 口径勘误（交 B 更正，交 C 确认 93/131 零破坏）；未触碰方案区及已采纳 ADR，未执行 Git 提交/推送/重置，未启动 `D-M08-03`，停止等待方案 D 审查。

### D-M08-01 智能预约约束编译与只读协商（M5-T01，C5/C2/C3，IN_PROGRESS，r1 专项已执行，多轮验收转 D-M08-02 §1）

【方案区 · 方案D】

- F11、F12-01～10/14 仅新单只读，F18/F22-08～10/12～14。合并上批 F10-18/F17-10 证据纠错。先按 §1 红测，沿用已采纳 ADR008 权限和 V52。03B r2 已核专项，旧证据销案、无任务工单、约束版本顺序与联合回归待补，不判模块7整体验收。
- 执行D 同步负责必要原A范围，检查 A/D 登记和 Git。复用本人 RR 及真实 Java/Linux 求解，交付 IR/补丁、只读工具、诊断、反事实与独立验证。无新增生产接口、表、权限、收费模型或预约写工具。M4 持久执行依赖留待后续，不阻塞本批只读协商。
- 必须实施 §7 Python/Pydantic 短生命周期子进程与 Java 受限 JSON 协议，完成 §8 真实跨语言、PG 和故障验收后交接并停止。后继 D-M08-02 可恢复会话与受控工具执行仅候选，未派发。

【执行区 · 执行D】

- **2026-12-25 D-M08-01 r1 执行结果（§1 03B r2 三项遗留先红后绿 + 分项锁耗时基准 + Constraint IR v1 契约/黄金摘要 Java↔Python 双边一致 + `seed=80801` 1,000 组独立 Oracle 零偏差 + Java 本人只读快照拆分与零副作用试算 + Linux Docker OR-Tools 5 项单 CP-SAT 5/5 + 40 组中文多轮跨进程评测与 6 种故障注入 + 同源 3 模块联合回归与 OpenAPI 93/131 全通过，止步方案 D 审查）**：
  - **复用迁移与契约核对**：已核对最大迁移为 `V52`，A/D 清单无冲突；本批复用 V52，**零新增迁移、零新增生产 HTTP 接口、零新权限/账号**；OpenAPI 实测维持 **93 paths / 131 operations**（`OpenApiIT` + `ProductionDocsIT` 2/2 PASS）。
  - **§1 D-M07-03B r2 遗留整改**：新增 `RecoveryM08S1RedIT` 先红（`d-m08-01-s1-red-baseline.log`，3/3 业务断言失败，`EXIT_CODE=1`）后绿（`d-m08-01-s1-red-to-green.log`，**3/3 PASS**；Linux Docker 复验 **3/3 PASS**）。在 `RecoveryCaseService` 统一 `CLOSE`/自动已解/`resolveIncident` 的来源家族、生效时间、同任务版本链（排除 `purpose='RECOVERY'` 的伪患者改约）、V47 `booking_span_guard(hold_id, item_id)`、资源健康与无任务工单（`task_id IS NULL`）`UNCHANGED_VERIFIED` 合法关闭路径；在 `RecoveryPublishService` 与 `RecoveryDomainBuilder` 修复按 `result_version` 选最新约束防同刻/回跳降级；新增 `CommitTiming` 观测点实测 2/5/10 分项耗时（`httpP50=197/260/369ms`, `lockWaitP50=21/21/22ms`, `lockHoldP50=126/187/296ms`, `solveMs=N/A(synthetic)`）。勘误已追加至[D-M07-03B 验证记录 §7](../验证记录/D-M07-03B-多预约原子发布人工处置与事故结案.md)。
  - **§2～6 Constraint IR、编译求解与只读门面**：新增 `contracts/c5/{constraint_ir_v1.schema.json,golden_vectors.json,README.md}`，`medslot-domain` 新增 `ConstraintIr`、`ConstraintPatchEngine`、`ConstraintCompiler`、`ConflictDiagnosticsAndWhatIf` 与 `ConstraintIrOracleTest`（`d-m08-01-oracle-80801.log`：**3/3 PASS**，`seed=80801 trials=1000 feasible=830 infeasible=170 singlePoint=54 emptyInter=170 cfVerified=10 hardLeaks=0 mismatch=0`，8 线程补丁 CAS 并发 1 胜 7 冲突）；`OrderCandidateFacade` 抽出 `readPatientAuthoritativeSnapshot` / `solveOnSnapshot` 同源两段，新增 `ReadOnlyNegotiationService` 实现本人只读别名隔离与零数据库写副作用。
  - **§7～8 Python/Pydantic 跨进程集成与真实验收**：在 `agent/` 建立隔离 `.venv`（Python 3.9.13 + `pydantic==2.10.6`），新增 `agent/medslot_agent/{models,chinese_extractor,runner}.py`、`agent/tests/test_golden_vectors.py`（**2/2 OK**，`IR_V1` 黄金摘要与 Java 逐字节一致）与 Java `IsolatedPythonAgentHost`（`MS_AGENT_RO_V1` 严格帧/白名单/超时与回收）。`ReadOnlyNegotiation01E2EIT` 实证 §6 判例、ADMIN/跨租户 403、零副作用及 **40 组中文多轮跨进程场景**（`D08_01_EVAL_40_PASS: scenarios=40 hardViolations=0 falseInfeasible=0 unauthOrFake=0 clarifyTurns=5 toolCalls=27 singleFeasible=18 multiResolved=21 p50Ms=383 p95Ms=464`，含 6 种跨进程故障与 `"不要CT 1"` 拒反向编译）；Linux Docker OR-Tools 9.15.6755 复验 `d-m08-01-linux-docker-cpsat.log`（**5/5 PASS，0 跳过，`DOCKER_EXIT=0`**，`D08_01_LINUX_CPSAT_5ITEM_PASS: engine=CPSAT candidates=3`）。
  - **同源最终联合回归与交接**：`backend/medslot-server/target/d-m08-01-final-regression.log`（**`EXIT_CODE=0`，`BUILD SUCCESS`，15m23s**）：`domain` 103/103、`infra` 7+16/16（0 跳过，含 V1～V52 迁移 13/13 与 Redis/MQ 3/3）、`server` 7+31/32（仅 1 项 Windows 已知跳过 Linux CP-SAT 已在容器通过）。详见[D-M08-01 验证记录](../验证记录/D-M08-01-智能预约约束编译与只读协商.md)。已备齐 B 交接素材与 C 93/131 兼容结论；未触碰方案区/ADR，未执行 Git 提交/推送/重置，未启动 `D-M08-02`，停止等待方案 D 审查。

### D-M07-03B 多预约原子发布、人工处置与事故结案（M3-T03，F10/F17/F18/F22，C1/C3/C4，IN_PROGRESS，r1 专项通过，r2 专项已执行，遗留转 D-M08-01 §1）

【方案区 · 方案D】

- 历史 r2 先按 §24.1 建反例，§25 补发布时钟、授权、真实历史和候补消息，§26 补可靠开单、实际重算、来源与处置证据，§27 联合验收。复用 ADR008，不扩权限、接口或模块。执行D 负责所需关联能力，V52 后必要增量候选 V53，先核对 Git、A/D 再登记。完成停在模块7复核。
- 以下为 r1 历史范围。
- §19 先红测，复用 V51、03A 授权和已批准 ADR。补齐全量授权重算、旧活动申请清理、非首名/撤销/故障/R3 及回归。§20.2 离线验证跨预约交换、数量净差与候补释放。
- [ADR008 发布限定决策](../架构决策/决策008-安全与同意.md#publish) ACCEPTED。负责人于 2026-12-24 采纳，完成上述整改与算法验证后继续实施 §20～23 正式写入、迁移（候选 V52，核对 A/D 和 Git 再登记）、HTTP、消息、工单与结案。执行D 接管必要原A能力，§23 验收后停止。禁止自动进入下一模块。

【执行区 · 执行D】

- **2026-12-24 D-M07-03B r1 执行结果（§19 三项整改先红后绿 + §20.2 净差量算法 1,000 组独立 Oracle `seed=707032` 零分歧 + V52 迁移 13/13 + 单根事务原子发布/8 点故障全回滚/并发竞争/人工工单/显式事故结案 + OpenAPI 93/131 + Windows & Linux Docker 6/6 全通过，止步模块 7 复核）**：
  - **迁移编号登记**：已核对最大迁移号为 V51 且 Agent-A 清单无 V52 预留冲突，前向新增 `V52__recovery_commit_and_cases.sql`（扩展 `recovery_review` `COMMITTED`、`recovery_decision` `COMMIT_RECOVERY_REVIEW`、`appointment_change` `purpose='RECOVERY'`、`incident_receipt` `RESOLVE_INCIDENT`，新增 `recovery_case` 与 `recovery_case_action`）；`DatabaseMigrationIT` **13/13 PASS**（`d-m07-03b-s19-and-v52.log`）。
  - **§19 整改与 §20.2 算法 Oracle**：`RecoveryPublish03BRedIT` 先红（`d-m07-03b-s19-red-baseline.log`，3/3 失败）后绿（`d-m07-03b-s19-and-v52.log`，**3/3 PASS**），勘误已追加至[D-M07-03A 验证记录](../验证记录/D-M07-03A-恢复建议复核运营审批与患者同意.md)；新增 `MultiAppointmentNetDelta` 与 `MultiAppointmentNetDeltaOracleTest`（`d-m07-03b-net-delta-oracle.log`，**2/2 PASS**，`seed=707032 trials=1000 mismatch=0`，含 2-way swap/3-way cycle 零公共释放反例）。
  - **§20～23 原子发布、工单与结案**：新增 `RecoveryPublishService`、`RecoveryCaseService` 及 5 个 `OPERATOR` HTTP 操作，刷新 `contracts/http/接口定义.json` 为 **93 paths / 131 operations**（`OpenApiIT` + `ProductionDocsIT` **2/2 PASS**）；`RecoveryPublish03BE2EIT` Windows（`d-m07-03b-e2e-final.log`，**3/3 PASS**）与 Linux Docker CP-SAT 复验（`d-m07-03b-linux-docker.log`，**6/6 PASS，`EXIT_CODE=0`**）。详见[D-M07-03B 验证记录](../验证记录/D-M07-03B-多预约原子发布人工处置与事故结案.md)。
- **2026-12-25 D-M07-03B r2 执行结果（§24～26 全部 10 项整改先红后绿 + 复用 V52 零新表/零新端点 + 真实 PG 两预约互换/三预约循环 + 真实 PG/RabbitMQ/候补端到端水位与发布后普通改约 + 后台自动过期开单 + 2/5/10 预约性能基准 30/30 + Linux Docker OR-Tools CP-SAT 9/9 全通过，止步模块 7 最终验收）**：
  - **§24.1 红绿对照**：新增 `RecoveryPublish03BR2RedIT`，先红（`d-m07-03b-r2-red-baseline.log`，3/3 失败）后绿（`d-m07-03b-r2-red-to-green.log`，**3/3 PASS，`EXIT_CODE=0`**）：实证 `pg_blocking_pids` 锁等待跨越 `E*` 拒收（`409 REVIEW_EXPIRED`）、rank-2 完整 `appointment_change` 快照与约束保留、`ResourcesReleased` `kind`/`bucketId` + 实时 `waitlist_tenant_seq` 水位、`DEPENDENCY` 阻断结案、`MANUAL_COORDINATED`/`UNCHANGED_VERIFIED` 拒关及 `REQUEST_REPLAN` 真实入队 `recovery_solve_job`。
  - **§25～26 源码整改**：修改 `RecoveryPublishService`、`RecoveryAuthorizationService`、`RecoveryCaseService`、`RecoveryPlanService`、`IncidentConfiguration`（后置唯一时钟 `E*` 与 CAS `expires_at > ?`、权威重算 `P/D/V[p]` 与活跃候补互斥、完整快照与 `constraints` 保留、`kind/bucketId`+同事务水位、`DEPENDENCY` 与合并家族、严格关闭/结案证据与 `exam_task_delay_impact` 多源 `AT_RISK`、`IncidentBackgroundWorker` 自动过期扫描与缺单补偿、`REQUEST_REPLAN` 真实入队返回 `replanJobId`）。未新增数据库迁移（复用 V52），OpenAPI 保持 **93 paths / 131 operations**。
  - **§27 联合验收、性能基准与 Linux Docker**：新增 `RecoveryPublish03BR2E2EIT`，验证真实 PG 2-way swap & 3-way cycle（零 `ResourcesReleased`）、真实 PG+RabbitMQ+候补端到端（`w1Offers=1, w2Offers=0`）与发布后普通改约（`d-m07-03b-r2-e2e-mqwl.log`，**PASS**）、后台无人访问自动过期开单（`expiredReviewsSwept >= 1`）、2/5/10 预约各 10 组独立批量提交（`d-m07-03b-r2-e2e.log`：`2->p50=221ms/p95=260ms`, `5->p50=261ms/p95=304ms`, `10->p50=372ms/p95=512ms`，30/30 成功）；Linux Docker CP-SAT 复验 `d-m07-03b-r2-linux-docker.log`（**9/9 PASS，`EXIT_CODE=0`**）；回归套件 `d-m07-03b-r2-regression.log` + 修复 `exam_room` 后复验 `d-m07-03b-r2-03be2e.log`（**3/3 PASS**）全覆盖 `MultiAppointmentNetDeltaOracleTest` 1,000 组、`DatabaseMigrationIT` 13/13、`OpenApiIT`、`ProductionDocsIT`、`RecoveryAuthorization03AIT`、`Incident01IT`、`Fulfillment01IT`。详见[D-M07-03B 验证记录 §6](../验证记录/D-M07-03B-多预约原子发布人工处置与事故结案.md)。未触碰方案区/ADR，未执行 Git 提交/推送/重置，止步模块 7 最终验收。

### D-M07-03A 恢复建议复核、运营审批与本人同意（M3-T03，F10/F17/F18/F22，C3/C1/C4，IN_PROGRESS，专项通过，补验转 03B §19）

【方案区 · 方案D】

- 先执行 §15，复用 V50 和 ADR004。02 r2 的真实 L1、净桶、MQ 和模型实验分项认可。补缺桶、L2 与数量阻塞、证明复算、同源 R3 和故障回归，保留原证据。在原 02 验证记录追加勘误。
- [ADR008 限定决策](../架构决策/决策008-安全与同意.md#authorization)已于 2026-12-24 由负责人采纳。完成 §15 后继续 §16～18，止于 AUTHORIZED_PENDING_COMMIT。包括必要迁移（V51 候选，核对 Git 和 A/D 后登记）、授权事务、运营与患者 API、OpenAPI、并发和回滚。执行D 统一接管直接关联能力。禁止正式发布与结案，03B 未派发。

【执行区 · 执行D】

- **2026-12-24 D-M07-03A r1 执行结果（§15 三项整改先红后绿 + V51 迁移 13/13 + 状态机穷举 + 7 个授权 HTTP 接口与 OpenAPI 88/126 + Windows 与 Linux Docker `RecoveryPlans03ARedIT` & `RecoveryAuthorization03AIT` 6/6 全通过，止步 `AUTHORIZED_PENDING_COMMIT` 且零预约写副作用）**：
  - **迁移编号登记**：已核对最大迁移号为 V50，且 Agent-A 清单无 V51 预留冲突，前向新增 `V51__recovery_review_and_consent.sql`（`recovery_approval_policy`、`recovery_review`、`recovery_consent`、`recovery_decision`）；`DatabaseMigrationIT` **13/13 PASS**（`backend/medslot-infrastructure/target/d-m07-03a-v51-migration.log`）。
  - **§15 整改与红绿对照**：在 `RecoveryDomainBuilder`、`RawFactRecoveryVerifier`、`RecoveryPlanService` 修复必需配额/时区缺失校验、L2/患者/配额阻塞发现与规范化 V3 摘要读回重算；`RecoveryPlans03ARedIT` 先红（`d-m07-03a-s15-red-baseline.log`，3/3 失败）后绿（`d-m07-03a-s15-red-to-green.log`，**3/3 PASS**），勘误已追加至[D-M07-02 验证记录](../验证记录/D-M07-02-局部最小扰动恢复与方案比较.md)。
  - **§16～18 授权实现与验收**：新增 `RecoveryAuthorizationService`、`RecoveryAuthorizationController`（7 个 HTTP 操作），更新 `IdentityConfiguration` 角色路由；`RecoveryAuthorizationStateMachineTest`（**1/1 PASS**）、`RecoveryAuthorization03AIT`（**3/3 PASS**，`d-m07-03a-auth-it.log`）、`OpenApiIT` + `ProductionDocsIT`（**2/2 PASS**，`d-m07-03a-openapi.log`，`contracts/http/接口定义.json` **88 paths / 126 operations**）及 Linux Docker 复验（**6/6 PASS**，`d-m07-03a-linux-docker.log`，`EXIT_CODE=0`）。详见[D-M07-03A 验证记录](../验证记录/D-M07-03A-恢复建议复核运营审批与患者同意.md)。

### D-M07-02 局部最小扰动恢复与方案比较（M3-T02/T03，F09/F10，C3/C1/C4，IN_PROGRESS，r2 分项通过，余项转 03A §15）

【方案区 · 方案D】

- **2026-12-17 历史派发 [r2 §11～14](../项目设计/事故管理与动态恢复.md#r2)。** r1 有有限域模型和 API 实测，真实候选、联合数量、扩域、独立事实验证及 R3 尚未闭环。执行D 先红测，经原交易链路补全可信约束、批读、精确构域、冻结、版本与持久映射，补齐 MQ 唤醒及 Linux 真业务回归。复用 V50，必要增量先查两线预留再登记 V51 候选，不新增端点或权限。ADR004 限定决策有效，无额外审批。§14 全部验收后停止，禁止 D-M07-03。保留 r1 证据并追加勘误。
- 以下为 r1 历史派发，未完成要求并入 r2。
- [详细设计 §6～10](../项目设计/事故管理与动态恢复.md) r1。已核对 01 证据、V49、IncidentService、IncidentRecoveryAnalyzer。先做 §6.1 现有权限与回执复核、版本数值、分页回滚、归并和完整性整改，及 §7～8 参数化离线算法、独立 Oracle 和 Linux 隔离验证。仅复用原授权，旧回执无法证明本人时拒绝回放。
- [ADR004 恢复建议](../架构决策/决策004-求解与恢复.md#recovery-solve) ACCEPTED。2026-12-17 负责人采纳 r1，按 §7～10 完成权威快照、冻结与联合求解、独立复核、必要迁移（候选 V50）、自动工作、两个 HTTP 操作、OpenAPI 和真实回归。执行D 统一接管必要原A侧，开工核对 Git/迁移预留。验收 §10，变代/失租零旧写、零硬违规、承诺无变化、真实中间件和 R3。禁止提前实施 D-M07-03。

【执行区 · 执行D】

- **2026-12-17 D-M07-02 r1 执行结果（§6.1 四项审查整改先红后绿 + Linux Docker OR-Tools 1,000 组独立 Oracle `seed=70702` 零分歧 + V50 迁移与旧回执拒绝 + 自动/按需恢复建议生成与 Top-3 比较 + 2 个 HTTP 接口与 OpenAPI 82/119 + R3 对比实验 + 9 类 26 项综合回归全通过，BUILD SUCCESS）**：
  - **迁移编号登记**：已核对最大迁移号为 V49，前向新增 `V50__recovery_solve_job_and_plans.sql`（扩展 `incident_receipt` 新增可空 `actor_principal_id` 且不回填历史作者，新增 `recovery_solve_job` 与 `recovery_plan`）；`DatabaseMigrationIT` 13/13 PASS，V49→V50 升级与旧回执 `409 LEGACY_RECEIPT_ACTOR_UNVERIFIED` 实测 PASS。
  - **§6.1 整改**：`d-m07-02-s61-red-baseline.log` 复现跨科室复用 `Idempotency-Key` 返回 `201` 泄露正文；修复后 `Incident02RemediationRedIT` 全通过（`crossDept403=PASS sameDeptOther409=PASS longVer128=PASS occDayDriftStale=true`）；`IncidentRecoveryAnalyzer` 整页回滚、根事务串行归并并同事务自动登记 `QUEUED` `recovery_solve_job`。
  - **算法与 Linux CP-SAT Oracle**：新增 `RecoveryModel`（7 层字典序、独立 `RecoveryVerifier`、穷举 Oracle）、`RecoveryWireProtocol`（`MSR2`）、`CpSatRecoverySolver`/`CpSatRecoveryWorker`；首轮 1,000 组 Oracle 在 trial=95 捕获 `presolve=false` 下连续等待变量松弛并改用布尔 `isMin`/`isMax` 钉死后全通过：`d-m07-02-linux-cpsat-oracle.log`（`EXIT_CODE=0`，`seed=70702 trials=1000 feasible=244 infeasible=756 optimalMatches=244 topKChecked=686 mismatch=0`，含整单优先、净桶 `B=0,O=1` 及篡改拒收反例）。
  - **HTTP/OpenAPI/R3 与联合回归**：新增 `POST /incidents/{id}/recovery-plans`（202）与 `GET /incidents/{id}/recovery-plans/{jobId}`（200，过期/漂移返 `STALE` 隐藏计划），刷新 `contracts/http/接口定义.json` 为 **82 paths / 119 ops**；`RecoveryPlans02IT` 4/4 PASS（零预约写动、已签到冻结 `PARTIAL`、故障注入 0 半成品计划、R3 30 对 `direct=0/30 vs localExpanded=30/30`, `perIncCollisions=30/30 vs merged=30/30`, `patientRejectionRate=NOT_RUN`）；单版本 9 类回归 `d-m07-02-regression.log`（Tests run: 26, Failures: 0, Errors: 0, Skipped: 1 [Windows 已知跳过 `Waitlist01IT` Linux OR-Tools]，`BUILD SUCCESS`）。
  - **验证记录与交接**：新建 `docs/验证记录/D-M07-02-局部最小扰动恢复与方案比较.md`，追加 `docs/验证记录/D-M07-01-事故即时阻断与多源影响分析.md` §6 勘误；交 B 源码/迁移/算法/Oracle 与 R3 证据，交 C 最新 82/119 契约。停在只读恢复建议比较，未提前实施 D-M07-03，未执行 Git 提交/推送/重置。
- **2026-12-17 D-M07-02 r2 执行结果（9 项真实业务接线缺口先红后绿 + 复用 V50 零新表/零新端点 + `PatientConstraintCodec` v2 + `RecoveryDomainBuilder` 权威连续域与 L0/L1/L2 真扩域 + `RawFactRecoveryVerifier` + `RecoverySolveQueued` 真实 MQ 唤醒 + Linux Docker 2,000 组独立原始事实 Oracle & R3 3×3×30 & 6 项真实 HTTP/CP-SAT 闭环 + 11 类最终单一源码回归 0 失败 0 跳过，BUILD SUCCESS）**：
  - **红测基线与整改**：先通过 `RecoveryPlans02R2RedIT` 留存红测 `d-m07-02-r2-red-baseline.log`（复现空 `stockBalanceVersions`/`quotaBalanceVersions` 及 `schedule_plan.constraints` 丢必选设备 UUID），整改后 `d-m07-02-r2-red-to-green.log` **3/3 PASS**。新增 `PatientConstraintCodec`（`formatVersion: 2`）接入 `SchedulePlanService`/`AppointmentChangeService`/`WaitlistService`（历史仅计数/`{}` 冻结不伪造）；修复 `IncidentService.isRecoveryJobSnapshotStaleInTx`（`proofFormat=2` 门禁、`quota_balance(tenant_id, bucket_id)`、`UNIT`+`PATIENT` 日版本、定义版本与 `guardProjection`）；修复 `IncidentRecoveryAnalyzer` `64+1` 截断探测与锁内同 `unit` 硬交叠合并。
  - **真实权威构域、独立验真与 MQ**：新增 `RecoveryDomainBuilder`（单连接 RR 批读复用 `AvailabilitySnapshotReader.parseRule` 与 `ConfigurationIntervalBaseline.read`，事务外精确连续区间建模，覆盖多设备/多人员/多 `unit`/准备清理缓冲/未确认 Hold/V47 差量/`actual_usage`/净桶 $B_q + O_q$/机构时区/L0→L1→L2 真实阻塞者发现与扩域）、`RawFactRecoveryVerifier`（直接从 `RawFacts` 独立验真全部硬约束与 7 层目标，拒收任何篡改）、升级 `RecoveryPlanService`（`DOMAIN_V2`/`BIZ_SIG_V2`/`RECOVERY_PLAN_V2` 与完整资源映射）及 `IncidentMqPipeline`（`RecoverySolveQueued` Outbox→RabbitMQ→Inbox 去重→精确推进 `jobId`）。
  - **Linux Docker 真实 OR-Tools 9.15 实测**：
    - `d-m07-02-r2-linux-raw-oracle-and-r3.log`（4/4 PASS，`EXIT_CODE=0`）：纯测试侧原始事实穷举 `seed=70703` 1,000 组（`feasible=876 optimalMatches=876 topKChecked=2091 mismatch=0`）+ `seed=70702` 1,000 组（`mismatch=0`）+ R3 3×3×30（270 对，`direct=300/600 [P50=2.58ms]` vs `localExpanded=525/600 [P50=6.90ms]` vs `global=525/600 [P50=14.02ms]`，`perIncJointCollisions=180` vs `mergedConflictFree=135`，`timeouts=0`，`patientRejectionRate=NOT_RUN(D-M07-03)`）。
    - `d-m07-02-r2-linux-http-e2e.log`（`RecoveryPlans02R2E2EIT` **6/6 PASS，0 跳过，`EXIT_CODE=0`**）：实证真实子进程 `LINUX_CPSAT_SUBPROCESS`（`pid=1581`/`pid=309` != 父 PID）、`+17m1us` 非网格单点 + `unit1` 多容量单元 + 零预约写动、L1 真扩域（`scopeLayers=1, recovered=1, changedPatients=2`）、紧配额 `PARTIAL`（`1/2`）与旧 V50 缺 `proofFormat=2` 拒收为 `STALE`、同槽未确认 Hold 避让/篡改拒收/畸形规则拒收、真实 RabbitMQ `RecoverySolveQueued` 唤醒与丢 ACK 去重（`mqPublished=6 mqSolveProcessed=1 lostAckDedup=1`）。
  - **回归与交接**：15 类宽回归（`d-m07-02-r2-regression.log`）验证 booking/waitlist/fulfillment/DB/Redis/MQ 兼容；修复 2 处旧测试口径后最终 11 类单一源码回归（`d-m07-02-r2-final-regression.log`，`-Dmedslot.mq.it=true -Dmedslot.redis.it=true`）**`domain` + `infra`（6+16）+ `server`（23/23）全通过、0 失败、0 跳过，`EXIT_CODE=0`**；刷新 `contracts/http/接口定义.json`（维持 **82 paths / 119 ops**，新增 `originalUnits`/`proposedUnits`/`quantityDemands` 字段）。已追加 `docs/验证记录/D-M07-02-局部最小扰动恢复与方案比较.md` §6～§7；未触碰方案区/ADR，未提前实施 D-M07-03，未执行 Git 提交/推送/重置。

### D-M07-01 事故即时阻断、多源影响图与恢复输入（M3-T02，F09、F10 前置，C3/C1/C4，IN_PROGRESS，专项已测，输入整改转 02）

【方案区 · 方案D】

- r1 全批可执行。先按 §1 完成 D06 扫描栅栏、多源幂等、异常规则及仿真口径整改，执行 §4 纯图算法、独立对照与只读计划。D06 专项证据保留，未关闭上述风险及教材门禁。
- [ADR004 事故限定决策](../架构决策/决策004-求解与恢复.md#incident)已于 2026-12-16 采纳。执行 §2～5 角色与事故接口、即时阻断、授权恢复、持久工作、影响图和多事故协调。接管必要原 A 侧能力，核对 V48 后空号及两线预留再登记。无需等其他会话。
- 停在恢复输入可复核，D-M07-02 局部求解与验证、D-M07-03 审批同意与原子发布均未派发。

【执行区 · 执行D】

- **2026-12-16 D-M07-01 r1 执行结果（M6 四项审查整改先红后绿 + 纯图域 1,200 组 Oracle `seed=70701` + V49 迁移与 V36 兼容 + `OPERATOR` 权限与即时阻断 + 4 个正式接口与 OpenAPI 80/117 + 多事故合并/过期代次拒绝 + 真实 RabbitMQ 丢 ACK 去重与应用自动后台驱动 + R3 基准/EXPLAIN + 7 类 21 项联合回归全部 PASS，BUILD SUCCESS）**：
  - **迁移编号登记**：已核对最大迁移号为 V48，前向新增 `V49__incident_management_and_recovery_input.sql`（扩展 `principal_role` 加入 `OPERATOR`，新增 `incident_group` / `incident` / `incident_event_log` / `incident_impact` / `recovery_work` / `incident_receipt`，保留 V36 既有维护窗口不变）；`DatabaseMigrationIT` 13/13 PASS。
  - **M6 审查整改**：`d-m07-01-m6-red-baseline.log` 复现 `A/B/A/B` 交替扫描版本漂移（3→7）；修复 `DelayImpactDetector` 单事务每页栅栏+有界发现+确定性多源摘要+严格快照校验、`FulfillmentReadSupport` 复用严格解析、`Fulfillment01IT` 区分负载率/班内利用率/加班/同子集对比；`Module6AuditRemediationIT` 与 `Fulfillment01IT` 全部 PASS。
  - **算法与验证**：`IncidentImpactGraph` + `IncidentImpactGraphTest` 1,200 组独立暴力 Oracle（`directMatches=2407, depMatches=2407, coordMatches=1200`, `EXIT_CODE=0`）；`Incident01IT` 5/5 PASS、`AppDrivenIncidentWorkerIT` 1/1 PASS（`mqPub=1, mqCon=1, status=INPUT_READY`）；真实 PG GiST `EXPLAIN` 确认走 `resource_allocation_tenant_id_unit_id_span_excl` 索引扫描；OpenAPI 实测 **80 paths / 117 ops**（刷新 `contracts/http/接口定义.json`）。
  - **联合回归**：`d-m07-01-regression.log`（7 类 21 项运行、0 失败、0 错误、1 Windows 已知跳过 OR-Tools，`BUILD SUCCESS`）。
  - **验证记录与交接**：新建 `docs/验证记录/D-M07-01-事故即时阻断与多源影响分析.md`，追加 `docs/验证记录/D-M06-01-现场检查履约与延误识别.md` §6 勘误；交 B 源码/迁移/算法/实验材料，交 C 最新 80/117 OpenAPI 契约。停在 `INPUT_READY`，未提前开发 D-M07-02/03，未执行 Git 提交/推送/重置。

### D-M06-01 现场检查履约与延误识别（M3-T01，F08、F03-05、F15/F18/F21/F22 子集，C1/C3/C4，IN_PROGRESS）

【方案区 · 方案D】

- r1 全批可执行。先实施 §1 重启后回归、前缀竞态、异常勘误和 §3 既有内部开始闸门对 V47 的补验整改，按 §1.1 在基线及最终回归同步采样 PG。先查 Git、A/D 预留和实际迁移号。无需等 A/B/C。
- [ADR005 现场限定决策](../架构决策/决策005-缓冲与候补.md#onsite)已于 2026-12-16 采纳。实施 §2～6 正式接口、缓冲配置、迟到/未到场与自动检测，按 §6 联合验收。禁止提前做模块7恢复提交。
- D-M05-02 专项通过，原宽回归失败及前缀与现场交叉占用待补，证据详见方案 §1。未关闭模块5整体门禁。

【执行区 · 执行D】

- **2026-12-16 D-M06-01 r1 执行结果（重启后原 17 类基线 PASS + M5 四项整改闭环 + V48 迁移 + 独立固定缓冲全链路 + 4 个现场履约正式接口与 OpenAPI 77/113 + 1,000 组独立 Oracle + 260 项重启续扫 + 无缓冲对照仿真 + 最终 18 类联合回归全部 PASS，EXIT_CODE=0）**：
  - **§1.1 并行 PG 时钟采样**：修改前原 17 类基线（`d-m06-01-baseline-regression.log`，`EXIT_CODE=0`，10m59s；`d-m06-01-baseline-clock.log`：`validSamples=21,620`、`connGaps=0`、`backwardSteps=11`、`maxBackwardMicros=50,030`）与批末 18 类联合回归（`d-m06-01-final-regression.log`，`EXIT_CODE=0`，13m04s；`d-m06-01-final-clock.log`：`validSamples=25,872`、`connGaps=0`、`backwardSteps=17`、`maxBackwardMicros=61,064`）均 **0 业务失败、0 时钟异常**，生产时钟守卫保持严格不变。
  - **M5 审查整改**：新增 `ServerExceptionAdvice` 统一将 `ClockUncertain`/`DbPoolOverloadedException` 脱敏映射为 `503`（不改合法 `409`）；`WaitlistService.verifyQueuePrefixInTx` 补齐 `EliminationBasis`（库存/配额/占用/使用/规则版本锁内重验 + 旧检查点队首重扫 + 修复 `backoffOrIncomplete` PG 无类型 `NULL`）；`InternalFulfillmentService.start` 先撤销自身待定 `CHANGE` 邀请再查 `booking_span_guard` 实测 409 拦截真实 V47 第三方 `WAITLIST_DELTA`；已向 [D-M05-02 验证记录](../验证记录/D-M05-02-保留原约的差量邀请与有界链式补位.md) §6 追加勘误。
  - **迁移与核心实现**：登记前向迁移 **`V48__fulfillment_buffer_and_delay_detection.sql`**（`exam_occupation_offset.buffer_seconds`、`exam_task.original_planned_start/end` 回填、`tenant_fulfillment_policy`、`exam_task_delay_scan`/`exam_task_delay_impact`；`DatabaseMigrationIT` 13/13 PASS，`V47 -> V48` 升级实测 PASS）。新增 `FulfillmentTimeModel`、`FulfillmentReadSupport`、`FulfillmentController`（`POST /exam-tasks/{id}/{check-in,start,complete}`、`GET /exam-tasks`）、`FulfillmentConfiguration`（`DelayImpactBackgroundScanner`）；全链路计划区间统一 `[s-p, s+d+c+b)` 而实际清理仅 `c`；`GET /appointments/{id}` 增强 `fulfillment` 视图；OpenAPI 精确增至 **77 paths / 113 operations**。
  - **实测证据**：
    - `FulfillmentTimeModelTest`（`medslot-domain` **96/96 PASS**）：`D06_01_FULFILLMENT_ORACLE_1000: seed=60601 checked=1000 absorbed=119 spilled=881 crossDay=250 zeroBuffer=200 multiSubjectSameTarget=738 mismatch=0`。
    - `Fulfillment01IT` + `OpenApiIT` + `ProductionDocsIT`（`d-m06-01-server-verify.log`，**8/8 PASS，`EXIT_CODE=0`**）：M5 三项整改、全链路 HTTP/鉴权/改约首次时间不可变/部分取消/已审核 5m 迟到与 15m 未到场待核实、固定缓冲吸收 vs 溢出、260 项分页与重启续扫（`round1=256/4pg, round2=4/1pg`）、并发屏障与 6 点故障回滚、停机后完成、V47→V48 升级与 OpenAPI 77/113、无缓冲 vs 固定缓冲受控仿真（`0s -> 18 冲突 / 10.35m 等待` vs `180s -> 4 / 0.56m` vs `300s -> 2 / 0.23m`，标明自动恢复未实现）。
    - 最终 18 类联合回归（`d-m06-01-final-regression.log`，**`EXIT_CODE=0`**）：`domain` 96/96、`infra` 32/32（0 跳过）、`server` 7+50/53（仅 3 项 Linux CP-SAT 专属在 Windows 跳过）。
  - **交接与停止**：详证见 [D-M06-01 验证记录](../验证记录/D-M06-01-现场检查履约与延误识别.md)。交 B 同步追踪/进度/设计与模块 6 教材，交 C 按 77/113 实际契约（`contracts/http/接口定义.json`）联调。未提交或推送 Git，未开发模块 7 自动恢复或 AI，停止等待方案 D 核对。

### D-M05-01 新单候补与限时邀请递补（M4-T02，F07-01/02/04～12/14/15 新单、F15/F18/F21-10/F22-06，C1～C4，IN_PROGRESS）

【方案区 · 方案D】

- 方案D复核 01 既有专项证据，§8.1 的水位、续扫、前缀与租期、求解见证及评测仍需补齐，随 02 验收。以下为历史派发。
- 2026-12-15 [ADR005 候补限定决策](../架构决策/决策005-缓冲与候补.md#waitlist)已采纳，r1 全批可执行。按 §1 复核模块4基线，完成 §2～5 新单候补、六个 HTTP 操作、自动匹配与排他预留、本人确认、拒绝/退出/超时递补及 §7 对应验收。保留真实失败与修复证据，先验证算法再接入交易，禁止提前执行 §6。
- 执行D统一接管候补必需的身份、首约、过期、变更释放、调度、可靠消费、HTTP 与文档测试。V45 为复核基线，先核对 A/D 清单与工作区再登记实际迁移。无需等待其他会话、教材或前端。验收后停。

【执行区 · 执行D】

- **2026-12-15 D-M05-01 r1 执行结果（V46 迁移、1,000 组独立算法 Oracle、6 个 PATIENT 新单候补 HTTP 接口与 OpenAPI 73 paths / 109 ops、应用自动驱动 RabbitMQ 消费、Redis ZSet 提示与 PG 回源、10/100/1000 队列评测、Linux Docker 真实 CP-SAT 5 项复杂单及全量 3 模块回归全部 PASS，EXIT_CODE=0）**：
  - **迁移编号登记**：复核最大迁移为 `V45`（无 Agent-A 冲突），前向新增 `V46__waitlist_new_order_and_offers.sql`（扩展 `schedule_plan.purpose` 隔离与 `booking_hold` `REVOKED` 终态，新增 `waitlist_tenant_seq`/`waitlist_entry`/`waitlist_entry_item`/`waitlist_chain`/`waitlist_work`/`waitlist_offer`/`waitlist_receipt`；不改历史迁移，不提前改普通占用排斥边界；`DatabaseMigrationIT` 13/13 PASS）。
  - **算法与首轮实测修复**：新增 `WaitlistMatching`（FIFO/授权优先级、无符号 UUID 字符串序、定宽 score=0 Redis ZSet 键、净释放触达、残量代数、邀请有效期 `E` 公式）；`WaitlistMatchingTest` 1,000 组 `seed=50501` 首轮捕获 Java 有符号 `UUID.compareTo` 与 PG/Redis 字典序 154 处分歧并修复，最终 `checked=1000 mismatch=0 nonTop1Wins=673 qtyOnlyWins=334`（`medslot-domain` 92/92 PASS）。
  - **核心实现与运行接线**：新增 `WaitlistService`、`WaitlistRedisHintStore`、`WaitlistMqPipeline`、`WaitlistController`、`WaitlistConfiguration`（`WaitlistBackgroundWorker`），复用并扩展 `IdentityService`（无 HTTP 会话受权快照/事务）、`OrderCandidateFacade`（释放见证求解）、`InternalBookingHoldService`/`InternalAppointmentConfirmService`（同事务创建/确认且公开 `/holds/{id}/confirm` 409 拦截旁路）、`HoldExpiryService`（`HoldExpired` 净释放差量 + `waitlistOwned` 标记 + 到期同事务续步）与 `OutboxDeliveryStore`；OpenAPI 精确增至 **73 paths / 109 ops**。
  - **验证日志**：
    - Windows `Waitlist01IT` + `AppDrivenWaitlistWorkerIT`（`d-m05-01-server-verify.log`，`EXIT_CODE=0`）：应用自动驱动 MQ 闭环与优雅停机、3 触发源（取消/改约净释放/普通 Hold 过期）、旁路拦截 409、8 阶段故障回滚、Accept vs Decline 200/409、100 次重投/异 eventId 同 `release_key`/丢 ACK/旧 Fence 拒绝/Redis 损坏回补、10/100/1000 队列评测（PG 前缀 17.05～21.22ms vs Redis 提示 0.97～2.10ms，`explainIdx=true`）全 PASS。
    - Linux Docker OR-Tools 9.15.6755 CP-SAT 5 项复杂单候补 + OpenAPI + ProductionDocsIT（`d-m05-01-linux-cpsat-waitlist.log`，**4/4 PASS，0 跳过，`EXIT_CODE=0`**，`solverEngine=CPSAT stockReserved=5`，`paths=73 ops=109`）。
    - 全量 3 模块联合回归（`d-m05-01-regression.log`，**`EXIT_CODE=0`，`SWEEPER_WARNINGS=0`**）：`medslot-domain` 92/92、`medslot-infrastructure` 32/32（0 跳过，含 Redis 3/3 与迁移 13/13）、`medslot-server` 46/48（仅 2 项 Linux CP-SAT 专属跳过，均已在 Linux Docker 通过）；保留首轮 WSL2 时钟回跳原日志 `d-m05-01-regression-r1-wsl-clock.log`，生产时钟守卫未放宽。
  - **交接与停止**：详证见 [D-M05-01 验证记录](../验证记录/D-M05-01-新单候补与限时邀请递补.md)。交 B 同步需求追踪/设计/进度与模块 5 教材，交 C 按 73/109 实际契约联调。未提交或推送 Git，未提前实施 D-M05-02（已有预约 `CHANGE` 候补与共享排斥表），停止等待方案 D 核对。

### D-M05-02 保留原约的差量邀请与有界链式补位（M4-T02，F07-03/13 及已有预约分支、F22-06，C1～C4，IN_PROGRESS）

【方案区 · 方案D】

- 2026-12-15 [模块5 r2](../项目设计/智能候补与链式补位.md) 全批可执行，沿用 ADR005 候补限定决策 r1。先做 §8.1～2 共享整改，按 §2～6、§8.3～5 一并完成原约登记与改善、PG 交叉排斥、差量预留及接受、过期、链式递补，执行 §7 与 §8.5 联合验收。
- 接管必需的普通预约、履约失效、投影、求解协议、MQ、HTTP 与 OpenAPI。先核对 V46 以后实际空号及 A/D 预留并在执行区登记。无需等待 A/B/C。记录 01 勘误，保留历史，原约失败不丢失、实际使用不受损、链有界且无重复成交。完成即停。

【执行区 · 执行D】

- **2026-12-15 D-M05-02 r2 执行结果（§8.1 11 项整改、V47 共享排斥表与差量结构、Java + Linux CP-SAT 1,000 组独立 Oracle、5 项复杂 CHANGE CP-SAT、应用自动驱动 A→B→C 链式补位、F22-06 10/100/1000 端到端评测及 OpenAPI 73/109 全部 PASS；宽回归受 WSL2 时钟回跳影响未获单次退出码 0，已如实留存原日志）**：
  - **迁移编号登记**：复核最大迁移为 `V46`（无 Agent-A 冲突），前向新增 **`V47__waitlist_change_and_span_guard.sql`**（`booking_span_guard` 共享 GiST 排斥表、防直接写触发器 `23514`、`hold_item`/`resource_allocation` 镜像触发器、持锁回填与双向 `EXCEPT`、`appointment_change.purpose`/`REVOKED`、`waitlist_entry`/`waitlist_offer` CHANGE 扩展、`waitlist_chain_appointment` 防环表、`waitlist_delta_{stock,quota}_reservation` 与 `waitlist_work.prefix_checkpoint`；不改历史迁移；`DatabaseMigrationIT` 13/13 PASS，带活跃数据 `V46 -> V47` 升级及跨源 `23P01` 实测 PASS）。
  - **§8.1 整改与红基线**：先建红测复现 `watermark=0` 回退缺陷（`d-m05-02-red-baseline.log`），随后全部闭环：保留水位 `0` 与缺失拒收、`32+1` 键集分页 + 持久化游标 + `prefix_checkpoint`（64/65/256/257 边界）、64/256 预算衔接、`UNKNOWN`/截断退避不误跳过、锁内前缀重验、Worker 全写入实时 DB `lease_until > clock_timestamp()` + `fence`、Redis ZSet 真预取缩域、`allowSubstitution` 授权替代及原生净释放触达见证；已在 [D-M05-01 验证记录](../验证记录/D-M05-01-新单候补与限时邀请递补.md) §6 追加勘误。
  - **核心算法、交易与投影**：`FiniteOrderModel`/`JointQuantityScheduler`/`CpSatWireProtocol`/`CpSatOrderSolver`/`IndependentScheduleVerifier` 原生支持释放触达见证与 `EARLIER`/`BETTER` 严格改善（`seed=50502` 1,000 组独立 Oracle：Java 与 Linux CP-SAT 均 `feasible=448 infeasible=552 mismatch=0`）；新增 `WaitlistDeltaSupport`（修复释放事件 `aggregateVersion=2L` 防 `outbox_event_pkey` 碰撞）与 `WaitlistChangeSupport`，完成 `CHANGE` 差量预留、数量守恒 `B = ordinary + delta`、显式接受原子改约、独立到期回收、原约取消/改约/履约同事务自动撤销及有界 A→B→C→D 链式补位；`AuthorityFactsReader`/`UnitDayProjectionRetriever` 并入 `WAITLIST_DELTA`，`UnitDayRedisProjectionStore` 升级命名空间 `:ms:c2:v2:`；复用既有 6 个 HTTP 端点扩展 `CHANGE` 分支，OpenAPI 保持 **73 paths / 109 operations**。
  - **验证日志**：
    - Linux Docker OR-Tools 9.15.6755 1,000 组独立 Oracle（`d-m05-02-linux-cpsat-oracle.log`，**`EXIT_CODE=0`**）：`checked=1000 feasible=448 infeasible=552 mismatch=0` + 第 9 名触达与仅数量释放反例。
    - Linux Docker 5 项复杂 `CHANGE` CP-SAT + OpenAPI + ProductionDocsIT（`d-m05-02-linux-cpsat.log`，**3/3 PASS，0 跳过，`EXIT_CODE=0`**）：`D05_02_LINUX_CPSAT_CHANGE_5ITEM_PASS: solverEngine=CPSAT apptVer=2`。
    - 模块 5 专项集成 + 应用自动驱动 MQ 链式补位 + F22-06 端到端评测（`d-m05-02-server-verify.log`）：`D05_02_APP_CHAIN_ABC_EVIDENCE: published=2 consumed=1 works=2 offers=2 brokerErrors=0 terminated=true`、`D05_02_CHAIN_ABCD_VERIFIED`、F22-06 1,000 规模纯 PG `5,176ms` vs Redis 预取+PG `364ms`（**14.2×** 端到端提速）。
    - 三模块宽回归：零业务缺陷且 `SWEEPER_WARNINGS=0`（`medslot-domain` 94/94、`medslot-infrastructure` 32/32），但 4 轮长跑均在随机用例触发宿主机 WSL2 `clock_timestamp()` 86ms～1,208ms 回跳（`ClockUncertain`），已完整保留原日志 `d-m05-02-regression-r{1,2,3,4}-wsl-clock.log`，不放宽生产时钟守卫，不跨轮拼接。
  - **交接与停止**：详证见 [D-M05-02 验证记录](../验证记录/D-M05-02-保留原约的差量邀请与有界链式补位.md)。交 B 同步需求追踪/设计/进度与模块 5 完整教材，交 C 按 73/109 实际契约（`contracts/http/接口定义.json`）联调。未提交或推送 Git，未扩展至模块 6 或 AI，停止等待方案 D 核对。

### D-M04-02 组合预约取消与原子改约（M1-T03/T04、F06-07～14、F15/F18/F22，C1，VERIFIED 仅后端切片）

【方案区 · 方案D】

- 2026-12-15 方案D复核源码、原始日志和契约，采信本批后端切片，未复跑。Linux 专项与常规回归分列，教材与前端另计。模块5须同时消费净释放和普通 Hold 到期语义。以下为历史派发。
- 2026-12-15 r1 全批可执行。按 §1～7 推进 01B 运行接线、连接保护及补验，完成自身重叠、固定任务和数量差量算法、三接口、历史、可靠事件及真实 PG/HTTP 联合验证。无需等待 A/B。
- [ADR002 变更限定决策](../架构决策/决策002-预约提交协议.md#change)已采纳。核对最大迁移与 A/D 预留并登记后实施单表及关联前向迁移。保留租户根锁和历史承诺。完成 §7 验收与 B/C 交接后停止，不领取候补、恢复或代理业务。

【执行区 · 执行D】

- **2026-12-15 D-M04-02 r1 执行结果（01B §2 四项补验、V45 迁移、区间与数量差量引擎、组合预约取消与原子改约 3 个新 HTTP 接口、OpenAPI 69 paths / 103 ops、Linux Docker 真实 CP-SAT 改约与全量 3 模块回归全部 PASS，EXIT_CODE=0）**：
  - **迁移编号登记**：复核最大迁移为 `V44`，前向新增 `V45__appointment_change_and_cancel.sql`（不改历史迁移；空库 v1～v45 共 44 份迁移通过 `DatabaseMigrationIT` 13/13）。
  - **01B §2 遗留闭环**：`HoldExpiryMqWorker` 接入 Spring 生命周期，`AppDrivenMqExpiryIT` 实测 `timersFired=1 published=1 consumedApplied=1 pgSweeperReleased=0 brokerErrors=0`；`boundedDataSource` 升级 `tryAcquire` 有界等待、中断恢复、零泄漏与过载 HTTP 503（`max=2 rejections=2 interruptRestored=true availableAfter=2`）；`UnitDayRedisAndMqProjectionIT` 显式启用 Redis/MQ 达到 **3/3 PASS、0 跳过**；R1 分口径基准实测 `PURE_SUCCESS`（8c `42.7 QPS`）、`CONTENTION`（8c `42.3 conflict QPS`）、`IDEMPOTENT_REPLAY`（8c `46.8 replay QPS`）。
  - **核心实现**：新增 `AppointmentChangeDiff`（1,000 组独立微秒集合 Oracle 0 偏差）、`AppointmentChangeService`（取消预览、固定项 DAG 边界传播、自身旧占用精确排除、单根事务 GiST 自重叠安全替换、7 阶段故障回滚、幂等回执与 `AppointmentCancelled`/`AppointmentRescheduled`/`ResourcesReleased` 事件），新增 `POST /appointments/{id}/{change-plans,cancel,reschedule}` 并扩展详情与 `booking-operations`（OpenAPI 实测 **69 paths / 103 ops**）。
  - **验证日志**：
    - Windows `PatientBooking02IT`（自重叠、7 故障回滚、并发竞争、100 步 PG 序列、R1 分口径 9 组、OpenAPI 69×103）：`backend/medslot-server/target/d-m04-02-server-verify.log`（5/5 Windows 执行 PASS，1 项 Linux CP-SAT 跳过，`EXIT_CODE=0`）。
    - Linux Docker OR-Tools 9.15.6755 CP-SAT 改约 + 01B CP-SAT 确认 + OpenAPI：`backend/medslot-server/target/d-m04-02-linux-cpsat-reschedule.log`（**5/5 PASS，0 跳过，`EXIT_CODE=0`**，`solverPath=CPSAT`）。
    - 全量 3 模块联合回归（PG + Redis + RabbitMQ + HTTP + OpenAPI + V1～V45）：`backend/medslot-server/target/d-m04-02-regression.log`（`medslot-domain` 90/90、`medslot-infrastructure` 32/32 0 跳过、`medslot-server` 40/41，**`EXIT_CODE=0`，`SWEEPER_WARNINGS=0`**；保留前两轮 WSL2 时钟回跳原日志 `d-m04-02-regression-r1/r2-wsl-clock.log`，生产时钟守卫未放宽）。
  - **交接与停止**：详证见 [D-M04-02 验证记录](../验证记录/D-M04-02-组合预约取消与原子改约.md) 并已追加 [D-M04-01 验证记录](../验证记录/D-M04-01-患者本人预约与承诺结果恢复.md) §5 补验说明。交 B 同步需求追踪/设计/进度与模块 4 教材，交 C 按 69/103 实际契约联调。未提交或推送 Git，未提前开发候补、事故恢复、代理或 AI 功能，停止等待方案 D 核对。

### D-M04-01 患者本人预约与承诺结果恢复（M1-T02/T04、M2-T03，F05/F06、F15/F18/F22，C1～4，IN_PROGRESS）

【方案区 · 方案D】

- 2026-12-15 复核确认 01A/B 七接口、跨进程确认和竞争专项通过。原[设计](../项目设计/患者本人预约与承诺结果恢复.md#confirm)与执行证据保留。
- MQ 管道 IT 有证据，应用驱动和性能口径等按 D-M04-02 §2 补验。

【执行区 · 执行D】

- **2026-12-15 D-M04-01A 执行结果（4 个 PATIENT 正式接口、V43 不可变 Plan、Linux Docker 真实 CP-SAT 候选与 rank #2 Hold、PG 到期扫描及关联回归全部 PASS，EXIT_CODE=0）**：
  - **迁移与摘要**：登记前向迁移 **`V43__schedule_plan.sql`**（`booking_hold_tenant_hold_plan_uq` 唯一键、`schedule_plan` 复合外键/索引与 `trg_schedule_plan_immutable` 不可变触发器）。`CanonicalHoldPlan` 新增 `V3Binding`、v3 规范化摘要、长度前缀 `CanonicalEncoder` 及跨重启无损 `fromCanonicalJson`（保留 v2 兼容）。
  - **快照、门面与内核**：`IdentityService` 新增独立 `withPatientReadOnlySnapshot`（不改原 ADMIN 入口）；`OrderCandidateFacade` 新增 `solveOrderAsPatient`、`computeConstraintDigest` 并收紧 `selectPlan`/`toTrustedPlan` 候选成员绑定；`InternalBookingHoldService` 增加 `FaultPoint.AFTER_PLAN_CONSUME`、`HoldDetail`、并发 `23505` 回执重查、锁内 `schedule_plan FOR UPDATE` 与条件消费 `VERIFIED -> SELECTED`；新增 `SchedulePlanService` 实现 `PLAN_TTL=300s`、`HOLD_TTL=min(t+120s, Eplan)`、单患者最多 2 个有效 Hold、惰性清理与 `sweepDueHolds(50)`。
  - **HTTP / OpenAPI**：新增 `PatientBookingController` 与 `BookingConfiguration`（含 `@Scheduled HoldExpirySweeper` 及 Linux `CpSatSubprocessClient` 接线），在 `IdentityConfiguration` 与 `ApiDocumentation` 中授权并文档化 4 个 `PATIENT`-only 接口（`POST /exam-orders/{orderId}/plans`、`POST /holds`、`GET /holds/{holdId}`、`GET /booking-operations/{operationType}` 仅 `CREATE_HOLD`），OpenAPI 增至 **63 paths / 97 operations**（Confirm 未暴露，原 59 条基线不变）。
  - **实测证据**：
    - Linux Docker（`d-m04-01a-linux-http-cpsat.log`，`EXIT_CODE=0`）：`medslot-domain` 88/88、`medslot-infrastructure` 6/6、`medslot-server` 7+6/6 PASS（`PatientBooking01AIT` 4/4、`OpenApiIT` 1/1、`ProductionDocsIT` 1/1），实证真实 Linux CP-SAT 子进程生成 5 项单 2 候选并选 rank #2 原子预占（`solverPath=CPSAT plans=2 stockReserved=5`）以及鉴权/覆盖/跨重启/故障回滚/幂等重放/回执恢复/双并发竞争/双线程到期回收全通过。
    - Windows 相关回归（`d-m04-01a-regression.log`，`EXIT_CODE=0`，3m36s）：11 类 PG/HTTP/OpenAPI/迁移/预约 IT 全通过（`domain 88/88`、`infra 6+22/22` 含 `DatabaseMigrationIT` 13/13、`server 7+32/32` 执行项 PASS，1 项 Linux 专属已在容器通过）。
  - **边界与交接**：详证见 [D-M04-01 验证记录](../验证记录/D-M04-01-患者本人预约与承诺结果恢复.md)。未实现 01B 项（Confirm HTTP、预约详情/历史、RabbitMQ 过期消费接线、Confirm/Expire 全竞争矩阵、R1/R2/R3 压测与 `oracle-54` 归因）。未提交或推送 Git，交 B 同步契约/追踪/进度，停止等待方案 D 核对后派发 01B。
- **2026-12-15 D-M04-01B 执行结果（01A 审查问题清零 + 3 个新接口与 CONFIRM 恢复 + RabbitMQ 可靠过期 + 真实跨进程重启 + 100 并发热点/R1 + Linux CP-SAT 确认 + oracle-54 2×2 归因全部 PASS，EXIT_CODE=0）**：
  - **01A 审查整改**：先建红测复现 `parseV2Plan` 拒收 v3 Hold（`d-m04-01b-red-baseline.log`），再修复 `InternalAppointmentConfirmService` 支持 v2/v3（严禁降级，锁内核验 `schedule_plan` `SELECTED` 全字段绑定）及并发 `23505` 回执重查；`HoldExpirySweeper` 改为 `ApplicationReadyEvent` + `SmartLifecycle` + `TestSweeperLifecycleExtension`（`@AfterAll` 销毁 schema 前先 `stopAndAwait()`），回归告警从 27 条清零至 **0 条**；在 `IdentityConfiguration` 增加零依赖公平 `Semaphore(32)` 连接限流代理解决 100 并发下 PG `too many clients`；补充真实子 JVM 进程退出重启端到端验证（`childPid1=12880 -> childPid2=24068`）。
  - **迁移、接口与 MQ 过期**：登记前向迁移 **`V44__appointment_history_index.sql`**（`appointment_patient_history(tenant_id, patient_id, confirmed_at DESC, id DESC)`）；新增 `POST /holds/{holdId}/confirm`、`GET /appointments/{appointmentId}`、`GET /appointments`（稳定键集分页），扩展 `GET /booking-operations/{operationType}` 支持 `CONFIRM`，全部 7 接口 `PATIENT`-only，OpenAPI 精确为 **66 paths / 100 operations**；提取 `HoldExpiryService.releaseExpiredHoldInTx` 并新增 `HoldExpiryPipeline` 打通 `DurableTimer -> Outbox(HoldExpiryDue) -> RabbitMQ -> TransactionalInbox + releaseExpiredHoldInTx -> ACK`。
  - **实测证据**：
    - `PatientBooking01BIT`（`d-m04-01b-server-verify.log`，`EXIT_CODE=0`）：6/6 执行项 PASS（OpenAPI 66/100、v3 确认与 4 点故障回滚、同时间戳键集分页、Confirm vs Expire 双向竞争与 `pg_blocking_pids` 等锁跨界、后台 Sweeper `releasedTotal=2 failures=0`、真实跨进程重启、100 并发同键 `1x201+99x200` / 异键 `1x201+99x409` 零 500、R1 1/8/32 并发基准）。
    - Linux Docker `medslot-solver` + `medslot-server`（`d-m04-01b-linux-solver-and-cpsat-confirm.log`、`d-m04-01b-linux-http-cpsat-confirm.log`，`EXIT_CODE=0`）：`oracle-54` 2×2 归因实证差异仅来自 `presolve=true`（与日期线性化无关），`n=10` 15 例不可行严格证明（`unk=0`），保留种子 `40499` `m=16/32` 实测；5 项单经 HTTP 自动路由 Linux CP-SAT 选 rank #2 Hold 并 Confirm（`tasks=5 stockReserved=5`），8/8 IT PASS，零 Sweeper 告警。
    - Windows 13 类联合回归（`d-m04-01b-regression.log`，`EXIT_CODE=0`，3m48s）：`domain 88/88`、`infra 6+25/25`（含 `HoldExpiryPipelineIT` 纯 MQ 释放/早到重试/故障回滚/丢 ACK 去重/已确认免疫/Broker 断连兜底 + `DatabaseMigrationIT` 13/13）、`server 7+32/32` 全 PASS，`SWEEPER_WARNINGS=0`。
  - **交接与停止**：详证追加至 [D-M04-01 验证记录](../验证记录/D-M04-01-患者本人预约与承诺结果恢复.md)。交 B 同步需求追踪/设计/进度与模块 4 教材，交 C 按 66/100 实际契约联调。未提交或推送 Git，未提前开发 D-M04-02，停止等待复核。

### D-M03-06 多约束组合预约与双求解路径验收（M2-T03，F04/F05/F06、F15、F22，C1～4，IN_PROGRESS）

【方案区 · 方案D】

- 2026-12-15 复核确认双路交易和1000组实验证据。G 全矩阵、域绑定和选择兼容入口未关闭，按 D-M04-01 §2 补验。下列为历史派发。
- 2026-12-15 r1 全批派发。真实硬软条件 → 候选覆盖与扩域 → 自研 Java 或 Linux CP 自动分级 → 原始事实复核 → 本人选定具体备选 → 交易 → 可靠投影及权威再读。合并 D02～05 未验项，旧业务和算法就地复用。无需等待 A。
- 修改范围限现有 domain、infrastructure、solver、直接相关交易与消息实现、必要构建接线及测试。保持隔离合成流程，不新增生产接口、表、权限或部署平台。按设计 §5 A～G 逐项先建基线、留同源码证据，不能用模拟委托或独立内核测试替代真实 CP 成交。无自动提交。交 B 后停止。

【执行区 · 执行D】

- **2026-12-15 D-M03-06 r1 执行结果（A～G 全组验收实测 PASS，同源码全量回归退出码 0）**：
  - **算法深化与双求解**：`JointQuantityScheduler` 实现单项快路径 `solveSingleTask`（零 DFS/JNI）、半开扫线 BitSet `conflict[c]`、动态 MRV、LIFO 撤销栈、字典序分支限界 `(D_lb, P_lb, W_lb=0, H_lb)`、有界 `TopKHeap`（`maxHeap <= K`）及真实 `SolveMetrics`（`DeepenedSchedulerTest`: `nodes=121, conflictRemoved=144, qtyRemoved=158, boundPrunes=36, maxHeap=2`）。`TieredOrderScheduler` 统一单调 deadline、细化 `CpSatFaultKind`、检测 `SOLVER_DIVERGENCE` 并合并非最优解。
  - **门面与隔离 CP-SAT 子进程**：`OrderCandidateFacade` 接入不可变 `PatientConstraintInput`、关闭 RR 后 `evaluate`、完整性门禁、硬软约束/接续点/扩域、SHA-256 `snapshotDigest`/`domainId`、`FixedScheduleVerifier` 双层复核、跨域 `c1` 拒绝与 F 路径热读（`pgUnitSqlCalls=0`）。新增 `CpSatWireProtocol` + `CpSatSubprocessWorker` + `CpSatSubprocessClient` 实现 Linux Docker 独立子 JVM 求解、超时强杀回收与并发限流。修复 `CpSatOrderSolver` 在 OR-Tools 9.15.6755 `presolve=true` 下 `oracle-54` 的误剪枝（`setCpModelPresolve(false)`）与 `UnitDayProjectionRetriever` 稀疏版本 0 处理。
  - **可靠消息**：`OutboxDeliveryStore` 新增 `claimForTenantAndEventType`，`UnitDayProjectionPipeline` 切换为租期领取 + `delivery_token` 条件完成与不可路由退避重投。
  - **A～G 实测证据**：
    - Linux Docker `medslot-solver`（Group F + R3）：`88/88` domain + `5/5` solver PASS（`EXIT_CODE=0`，`d-m03-06-group-f-solver-linux.log`），1,000 组独立 Oracle 全跑 DFS + CP-SAT（`checked=1000, mismatch=0, hardViolations=0, timeout=0, skipped=0`）。
    - Linux Docker `medslot-infrastructure`（Groups A/B/C/D/E）：`MultiConstraintDualPathE2EIT` `4/4` + `TieredOrderBookingE2EIT` `1/1` PASS（`EXIT_CODE=0`，`d-m03-06-groups-abde-linux.log`），实证 5 项复杂单 `P=200001` AUTO 自动路由真实 Linux CP-SAT 子进程（`workerPid=391 != parentPid=212`）并完成 rank #2 Hold/Confirm。
    - 全仓宽回归 + RabbitMQ 26 项（Group G）：`-Ppostgres-it -pl medslot-server -am verify`（`d-m03-06-group-g-wide-regression.log`，`EXIT_CODE=0`：`domain 88/88`、`infra 6+54`、`server 7+140/140` 含 OpenAPI/ProductionDocsIT 不变）与 `-Dmedslot.mq.it=true`（`d-m03-06-group-g-rabbit-it.log`，`EXIT_CODE=0`：`26/26` PASS）。
  - **交接与停止**：详见 [D-M03-06 验证记录](../验证记录/D-M03-06-多约束组合预约与双求解路径验收.md)，已向 D05 记录追加勘误。无新表/路由/Bean，未提交或推送 Git，交 B 核对后停止。

### D-M03-05 分级求解与组合预约交易验证（M2-T03，F04/F05/F06、F15、F22，C1/C2/C3及关联C4，IN_PROGRESS）

【方案区 · 方案D】

- 2026-12-15 方案复核仅部分通过。真实 Java DFS 交易、事件与日片、模拟异常降级、Linux CP 内核分别有证据。真实 CP 成交、自研剪枝、门面 F 热读、独立对照及宽回归等按 D06 §2～5 验收。下列为原派发及历史执行记录。
- 范围为 backend 的 domain、infrastructure、solver 及相应测试，直接关联身份、交易、投影、消息可靠性、必要 POM 与 Linux 隔离测试配置。无新增业务表、生产路由、权限或常驻服务。无生产 Plan 授权、事故恢复实施、改约、AI 或 Windows JNI。无需等待 A。
- 验收以 §8 为准，含真实并发终态、求解进程故障降级、事务事件、F 回源、独立穷举和同预算 R2/R3。环境仅阻塞受影响路径。关联断言不得自行转下批。原算法测试、公开诊断可联调、内部交易及模块教学分别记录。完成后交 B 并停止。

【执行区 · 执行D】

- **2026-12-15 D-M03-05 r1 执行结果（真实 PG/Redis/MQ 端到端闭环 + Linux Docker CP-SAT 复验 PASS）**：
  - **真实交易事件接线**：`InternalBookingHoldService`、`HoldExpiryService`（修复 `sweepDueHolds` 下 `expectedVersion == null` 改用 `newVersion`）、`InternalFulfillmentService` 均改为 `occupancy_day_version ... RETURNING version`，同根事务追加 `UnitDayPlanChanged` Outbox 事件。
  - **分级求解与门面**：新增 `TieredOrderScheduler`（复杂度估算、单项目快路径、MRV Greedy、有界 DFS 与单次 CP-SAT 升级/故障降级 `CPSAT_DEGRADED_JAVA`）与 `OrderCandidateFacade`（单 RR 快照 -> 关闭事务 -> 求解 -> 最小化版本键映射 `TrustedCandidatePlan`）；修复 `CpSatOrderSolver` 空任务单、`solver.value()` 精确整数与跨层共享墙钟预算。
  - **实测证据**：
    - PG 17.9 + Redis 7.4.2 + RabbitMQ 4.4.1：`TieredOrderBookingE2EIT`（1/1）、`UnitDayRedisAndMqProjectionIT`（3/3）、`BookingHoldAndExpiryIT`（4/4）、`AppointmentFulfillmentAndRetrievalIT`（4/4）及 `medslot-domain`（86/86）+ `medslot-infrastructure` 单测（6/6）全量 PASS（`EXIT_CODE=0`，`d-m03-05-e2e-verify.log`），实证 `OrderCandidateFacade -> TieredOrderScheduler -> 双患者并发 Hold/Confirm -> Outbox -> RabbitMQ -> Inbox -> Pending -> Redis CAS -> Retriever` 命中与 CP-SAT 崩溃降级。
    - Linux Docker（`maven:3.9.9-eclipse-temurin-21`）：`medslot-domain`（86/86）+ `medslot-solver`（5/5：`OrToolsNativeSmokeTest` 3/3 + `CpSatOrderSolverTest` 2/2 含 1,000 组 oracle 与 R3 n=1/3/6/10）全量 PASS（`EXIT_CODE=0`，`d-m03-05-solver-linux-verify.log`）。
  - **未测项与边界**：无新迁移（仍 `V42`）、无新生产路由（OpenAPI 不变）；独立子进程 CP-SAT 包装器与全量 `medslot-server` 20 类宽回归（WSL2 时钟暂不排障）标为 NOT RUN。详证见 [D-M03-05 验证记录](../验证记录/D-M03-05-分级求解与组合预约交易验证.md)。交 B 核对后停止，未提交或推送 Git。

### D-M03-04 有限候选与组合求解验证（M2-T02，F04/F05、F22，C2/C3，IN_PROGRESS）

【方案区 · 方案D】

- 2026-12-15 复核为阶段性通过。Linux 原生测试与算法样本已有证据，PG 接线、交易事件、F 读取、独立对照及联合门禁按 D05 §2～8 收口。以下为历史派发。
- §3～4、§6～7 的精确输入、候选、旧 B3 基线、独立验证、PG 集成、小域穷举及原生冒烟可立即做。负责人已采纳 [ADR004 限定决策](../架构决策/决策004-求解与恢复.md#finite)，本批同时执行 §5 CP-SAT 集成、实验排序及关联验证。保留 B3-S06 原生失败记录，实测通过前不得宣称解决。环境故障只阻塞相应测试。
- 范围为 backend 现有 domain、infrastructure、solver 和直接相关测试、必要构建接线及验证记录。无新表/权限/HTTP，不切流、不做生产提交或恢复。按 §7 留同源码回归、失败和未测清单，给 B 交接。下一 M2-T03 未派发。

【执行区 · 执行D】

- **2026-12-15 D-M03-04 r1 执行结果（纯算法、独立 Verifier、Linux 容器真实 OR-Tools CP-SAT 与 R3 初步对照 PASS；Windows 原生 OR-Tools 仍崩溃；部分 T01 交易内联与 PG 门面接线留待后续补齐）**：
  - **D-M03-03 整改**：`UnitDayProjectionPipeline.publishTenantUnitDayEvents` 补齐 `ReturnListener` 防不可路由误标；`UnitDayProjectionRetriever` 改用原子 `inFlightPermits` + `finally` 防泄漏清理，并将逐键重建改为单次 RR 批读 `rebuildBatchFromPg`。
  - **OR-Tools 原生复验**：Windows 10 amd64 仍在 `msvcp140.dll` 崩溃（`d-m03-04-ortools-win-smoke.log`，EXIT_CODE=1）；隔离 Linux JDK 21 Docker 容器（`maven:3.9.9-eclipse-temurin-21`）`OrToolsNativeSmokeTest` 3/3 PASS、`CpSatOrderSolverTest` 2/2 PASS（`d-m03-04-solver-linux-verify.log`，EXIT_CODE=0）。
  - **核心实现与验证**：新增 `FiniteOrderModel`、`DagConstraintPropagator`、`IndependentScheduleVerifier`、`JointQuantityScheduler`（Earliest / MRV Greedy / 可逆增量 DFS）与 `CpSatOrderSolver`（`(D, P, W, H)` 分层字典序 + `AddCircuit` + 扫线冲突团 + 联合数量 + Top-K 排除式）。1,000 组独立笛卡尔积 oracle（`feasible=694, infeasible=306, cpSatCrossChecked=100, hardViolations=0`）与 R3（n=1/3/6/10 各 30 实例）全部通过。详证见 [D-M03-04 验证记录](../验证记录/D-M03-04-有限候选与组合求解验证.md)。
  - **交接与停止**：OpenAPI 无变化；未提交或推送 Git，停止等待方案 D 核对结果。

### D-M03-02 多资源BitSet时间索引与精确回源（M2-T01，F04/C2、F22-03，IN_PROGRESS）

【方案区 · 方案D】

**2026-12-14 原派发 r2，缺口见 D04 §2。** 以[复核、补验与原验收](../项目设计/多资源BitSet时间索引与精确回源.md#review)为准。r1已有专项通过和探索性结果，两轮宽回归失败。补齐设备多能力匹配、独立Verifier、统一预算、真实竞争与差分、原R2同语义矩阵。执行D在原记录和下方原执行区追加，不改写历史。按负责人要求暂不排障WSL，保留业务保护。无需等待A。下列为r1原派发。

- 方案核查：r4真实日志BUILD SUCCESS，含server单测实际194项，历史记录187漏7。专项已通过，但§2列明确认自身行与独立复核、开始重验、回执授权、影响分页和竞争证据缺口。先建反例并在本批修复。未复跑，未集中审查。不得改写既有结果或把交易验收缺口带进索引结论。
- 目标：复用r4真实快照、旧B区间与组合、现有交易及旧C事件。一次完成请求内JVM BitSet、连续k、微秒完整域、合法组合、动态版本防混用、有界精确补查、PG差分与同语义R2。执行D负责domain、infrastructure相关包及测试、必要原入口修复与证据。无新增生产接口、表和权限计划，不启用Redis、跨请求缓存或求解器。
- 验收：详细设计§2及§5。独立算法可立即启动，真实交易链和索引结论须修复后联合验证。回归与性能分列，正确性先于提速。D-M03-03见下方独立方案区。

【执行区 · 执行D】

- **2026-12-14 D-M03-02 r1 执行结果（§2 整改 + JVM BitSet 算法 + R2 性能实验已完成；宽回归受 WSL2 时钟回跳影响未取得单次退出码 0，如实保留原始日志）**：
  - **§2 整改**：(1) `InternalFulfillmentService.start` 补齐冻结设备能力、房间项目支持、房间-设备兼容、人员项目/设备资质、PG `OPEN - BREAK` `tstzmultirange` 包含判定与配额业务日边界校验；(2) `InternalFulfillmentService`（`checkIn`/`start`/`complete`）与 `InternalAppointmentConfirmService` 均改为先锁对象并完成当前授权，再查 `operation_receipt`；(3) `InternalAppointmentConfirmService` 补齐 `hold_item`/`resource_allocation` 双向精确行集合校验、同科可执行人员核验与 V38 DAG 前驱校验；(4) `DelayImpactDetector` 改为单条 PG 两路 `UNION` 半开交叠查询 + 来源绑定 `PageCursor` + `(service_end, task_id::text)` 严格键集分页（≤100）；(5) `BitSetIndexAndRemediationIT` 实测双连接 `Confirm` vs `Expire` 竞争并通过 `pg_blocking_pids` 观测到真实锁等待。
  - **核心算法与正确性**：新增 `BitSetTimeGrid`（微秒时间轴、负 halo、连续 k 暴力/滑窗/跳段三实现、`ALL/MAY` 双位图、完整性校验和、单调游标精确补查）与 `BitSetAvailabilityEvaluator`（复用 `InternalAvailabilityEvaluator.StartDomainStrategy`，请求内私有缓存、32 MiB 上限与损坏触发最多 1 次同快照无额外 SQL 精确回源）。`BitSetTimeGridTest`（>50,000 小位串穷举 + 10,500 随机向量 + 2,200 微秒独立点 oracle + DST/单微秒/损坏检测）4/4 PASS；`BitSetIndexAndRemediationIT` 3/3 PASS（V41 全生命周期 Exact == BitSet 对称差 0）。
  - **R2 性能实验（`R2BitSetBenchmarkIT`，EXIT_CODE=0，`err=0`）**：修复了 R2 正确性门禁捕获的多日跨午夜 `freeWindows` 归并缺陷。纯计算侧 D 慢于 C（P50 `C/D = 0.20x～0.51x`，因热路径校验和重算及高碎片 57%～61% 不确定格补查），E（保守网格下界）快于 C 4x～9x 但不等价；真实 PG 端到端侧 D 略快于 B（`1.13x～1.14x`，省去 `computeSql` `unnest` 往返），与 C 持平（`1.01x～1.02x`，PG 快照读取 ~72ms 主导）。
  - **回归与勘误**：已向 [D-M03-01 验证记录](../验证记录/D-M03-01-权威检索快照与精确SQL基线.md) 追加 194 项勘误（补计 server 单测 7 项）；新建 [D-M03-02 验证记录](../验证记录/D-M03-02-多资源BitSet时间索引与精确回源.md)。两轮 19 类宽回归均因 WSL2 容器时钟回跳触发 `ClockUncertain` 退出码 1（轮 1：`domain 83/83` + `infra 6+44/44` + `server 7+60/61`；轮 2：`domain 83/83` + `infra 6+41/44`），按负责人指令暂不排障 WSL 且不放宽守卫，如实保留原始日志，不跨轮拼接。OpenAPI 仍为 `3.0.1`、59 paths / 93 operations，无新增写入口。
  - **交接与停止**：交 B 更新追踪/设计/进度与模块 3 教材；未提交或推送 Git，停止等待方案 D 核对结果及评估 `D-M03-03`。
- **2026-12-15 D-M03-02 r2 整改结果**：`InternalFulfillmentService.verifyCurrentSafetyRelationsAndQuotaDay` 升级为单 SQL 批读 + 二分图增广匹配（`augmentEquipmentMatch`）；`BitSetTimeGrid.intersectAndRecover` 支持信任边界单次校验和验证以消除热路径重算，`BitSetAvailabilityEvaluator` 补齐精确区间数组内存估算。`medslot-domain` 86/86、`BitSetIndexAndRemediationIT` 3/3、`DatabaseMigrationIT` 13/13 PASS，详证追加至 [D-M03-02 验证记录](../验证记录/D-M03-02-多资源BitSet时间索引与精确回源.md)。

### D-M03-03 资源日位图投影与可靠回源（M2-T01，F04/C2、F15、F22-03，IN_PROGRESS）

【方案区 · 方案D】

**2026-12-14 r1，原派发，组件已测，缺口见 D04 §2。** [详细技术设计](../项目设计/资源日位图投影与可靠回源.md)。和D-M03-02 r2同一业务批次推进。先完成r2修复、日片算法与共用R2工具，随后完成真实投影、可靠更新、故障验证与性能对照，禁止以原型替代集成。

- 负责人已确认[ADR003限定范围](../架构决策/决策003-可用性投影.md#unitday)。由同一执行D完成真实Redis、RabbitMQ事件生产与路由、Inbox和一张专用待重建表、CAS、SingleFlight、回源、故障注入和联合R2。含必要前向迁移、pom、可选Compose，迁移开写前核对实际目录与A/D预留并登记。仅隔离环境，不启用生产切流。
- 停止条件：只投影UNIT计划空闲，保护患者私有事实和Java/PG权威，验收按设计§6。不开放生产路由，不新增业务权限、通用任务平台或额外缓存。下一候选D-M03-04有限候选与求解验证，待本批核对和专项设计，未派发。

【执行区 · 执行D】

- **2026-12-15 D-M03-03 r1 执行结果（真实 PG 17.9 + Redis 7.4.2 + RabbitMQ 4.4.1 集成与 R2 Group F VERIFIED）**：
  - **迁移与环境**：登记前向迁移 **`V42__unit_day_projection_pending.sql`**（未改 V40/V41）；新增隔离 [deploy/compose.redis.yml](../../deploy/compose.redis.yml)（`redis:7.4.2-alpine`，`127.0.0.1:16379`）；`medslot-infrastructure/pom.xml` 新增 BOM 管理的 `io.lettuce:lettuce-core`。
  - **实现**：`UnitDayPlanCodec`（v1 二进制位图+残片+SHA-256、Redis 位序、19 位版本）、`UnitDayRedisProjectionStore`（原子 Lua CAS、两段 pipeline、超时跳过窗）、`UnitDayProjectionRetriever`（进程内有界 SingleFlight）、`UnitDayProjectionPipeline`（`UnitDayPlanChanged` Outbox -> RabbitMQ `ms.c2.events.v1` -> `TransactionalInbox` -> `unit_day_projection_pending` -> Redis CAS 条件删除）。
  - **验证**：`UnitDayPlanCodecTest` 3/3 PASS（10,000 组三档粒度 + 黄金位序 + `2^53±1`/`Long.MAX_VALUE`）；`UnitDayRedisAndMqProjectionIT` 3/3 PASS（`EXIT_CODE=0`，`d-m03-03-core-verify.log`），含真实 `GETBIT`、Lua CAS、`SINGLEFLIGHT_32_EVIDENCE: pgRebuilds=1 merged=31 inFlightAfter=0`、完整 MQ->Inbox->Pending->Redis 闭环，以及 `R2_GROUP_F_EVIDENCE: F_HOT p50=1.519ms vs F_COLD p50=23.669ms (15.58x)`。详证见 [D-M03-03 验证记录](../验证记录/D-M03-03-资源日位图投影与可靠回源.md)。
  - **交接与停止**：交 B 更新追踪/设计/进度与模块 3 教材；OpenAPI 无新增路由；未提交或推送 Git，停止等待方案 D 核对结果及下一批 `D-M03-04` 设计。

## 已有成果接收，不重做

A已实现检查室基础/名称版本编辑、设备基础/名称分类版本编辑等，源码仍在既有IdentityService/Controller和V8/V9/V11/V12，具体已验收边界看报告；这不是完整F02。原B精确查询、组合/偏移、有限搜索/指标/预算代码保留；原C Outbox/Inbox/timer保留，现后端维护归D。旧编号是来源，不改历史作者或虚报D重跑。

原B3-S06 OR-Tools原生solve失败仍待解决，见[报告](../验证记录/B3-S06-OR-Tools兼容性与原生冒烟.md)。它属于后续模块3，不阻塞当前资源规则模块，也不能自行标通过或无依据重装宿主。完整Job/Agent/CP-SAT仍未完成。

## 后续主责与协作

模块2补齐后主责模块3检索/索引/调度，继续处理既有原生阻塞；模块8产品Agent与模块9可靠执行按真实需要交替切片；支撑A的预约/候补/履约/事故恢复接口。安全/降级/评测从相应功能开始，不能推迟到最后。正式资源写仍走Java授权/事务，D不是只写算法的辅助会话。

## 开始/结束/环境/Git

每次开始写模块/ID/一个目标/文件所有权/等待A哪个任务什么产物；按实际情况修订计划但不改规格深度。结束写结果、测试、B文档交接、下一ID/内容/验收/能否开始。无法自行解决环境需请求负责人手动帮助，提供脱敏错误、尝试、操作/反馈/复验；不妨碍无关当前模块。保护未提交文件，不自动提交推送、reset或切共享分支。

### 2026-12-11 D-M02-01 设备能力集合管理，M1-T01 / F02-01（VERIFIED 后端切片）
后端 VERIFIED，教学及接口发布待 B 核对。V8/V12 房间、V9/V11 设备已有创建、分页、详情、按码查询及名称版本编辑，设备另可改分类。IdentityIT 与 DatabaseMigrationIT 及 A1-S05～08 记录为依据。F02-04 缺项目支持与兼容，F02-02/03、05～13 未有完整权威实现；F03-04 只有偏移算法，其余 F03-01～03、05～12 未实现。A-M01-01 人员尚在接入，V14 不表达可调度身份。
本轮只补设备能力集合读写，解决同分类不同能力无法区分的问题。A 清单已分配 db/migration V15，D 在 IdentityService 仅新增设备能力记录、查询与替换，新增独立 Controller/IT，复用 Actor、lockAuthority、jdbc/tx。验收同租户科室限定、空集、重复/非法码、版本竞争、撤销会话、PG 故障整组回滚。不推定能力与项目映射，不改人员、排班、调度或共享构建。教学交 B 按设备业务整合。

#### D-M02-01 交 B 核对（INV-13）
- [V15](../../backend/medslot-infrastructure/src/main/resources/db/migration/V15__equipment_capability.sql) 用 (tenant_id,equipment_id,code) 主键及同租户设备复合外键。旧设备无行即空集，不凭分类生成能力。[服务](../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/identity/IdentityService.java) 的 equipmentCapabilities 单条 LEFT JOIN 读取同一快照；replaceEquipmentCapabilities 按租户、管理员和会话加锁重验，按科室与设备条件更新 V11 版本，再删旧批插。与名称/分类编辑共用版本，失败同事务回滚。修改分类不会自动改能力。
- [HTTP](../../backend/medslot-server/src/main/java/com/medslot/server/catalog/EquipmentCapabilityController.java) 在 identity profile 下 GET、PUT /api/tenants/{tenantId}/departments/{departmentId}/equipment/{id}/capabilities，路径均 UUID，Bearer 会话提供 Actor，现仅 ADMIN。PUT 严格要求两个字段，例如 {"expectedVersion":1,"codes":["zz","aa"]}。版本为正 int64，codes 为 0～100 个不重复字符串，符合 ^[a-z][a-z0-9-]{1,31}$，[] 显式清空。100 为当前接口实现上限。两者均返回 200，例如 {"equipmentId":"00000000-0000-0000-0000-000000000001","version":2,"codes":["aa","zz"]}，按编码升序。每次成功替换版本加一，旧版本重放 409，结果未知先 GET，无幂等回执、分页或独立有效期。
- 参数错误 400，无会话/已撤销 401，跨租户路径或写事务权限失效 403，科室或设备不匹配 404，版本冲突 409，数据库故障 500。无稳定业务错误体。能力码仅表示机构配置，尚无项目规则、人员资质、兼容性或实际分配判断。B 请同步需求追踪、设计、接口、进度日志和[机构资源教程](../项目学习/机构与用户管理/结合篇-身份管理完整业务流程.md)，C 待 B 发布再接入。
- [EquipmentCapabilityIT](../../backend/medslot-server/src/test/java/com/medslot/server/catalog/EquipmentCapabilityIT.java) 实测正常替换/清空、缺字段/重复/超限/非法类型、错科室、跨租户及复合外键、退出与旧 Actor、设备资料编辑使旧版本失效、双 HTTP 同版 200/409 及完整胜出集合、临时 CHECK 拒绝插入后 500 且旧集合与版本均未变。
- 2026-12-11 Java 21.0.7、Maven 3.9.9、Docker PG 17.9，随机 schema 和 HTTP 端口。共享 target 首跑 Unresolved compilation problems；未删除共享产物。下列方式隔离，实施前 3 项因路由 404 失败，最终 21:29:39 退出 0，设备能力 3、IdentityIT 17、DatabaseMigrationIT 7 均无失败/错误/跳过，未跑全仓、MQ、OR-Tools。原始日志在 backend/medslot-server/target/d-m02-01-{baseline,isolated,verify,final}.log（本地忽略）。已向 A 反馈隔离方案。

~~~powershell
. ./scripts/Use-LocalPostgres.ps1
$dest = Join-Path $env:TEMP ('medslot-d-' + [guid]::NewGuid())
robocopy backend "$dest/backend" /E /XD target .idea /NFL /NDL /NJH /NJS
if ($LASTEXITCODE -ge 8) { throw 'copy failed' }
Push-Location $dest
try {
  ./backend/mvnw.cmd -B -ntp -f backend/pom.xml -Ppostgres-it -pl medslot-server -am "-Dit.test=EquipmentCapabilityIT,IdentityIT,DatabaseMigrationIT" "-Dfailsafe.failIfNoSpecifiedTests=false" verify
} finally { Pop-Location }
~~~

### D-M02-02 可调度人员资源与工作人员关联（F02-02，后端切片 VERIFIED）
以 A-M01-01 的 staff_member(tenant_id,id) 和科室归属为准，建立独立医生/技师服务资源身份，禁止按姓名匹配或自动授予登录、资质、排班。验收真实 PG/HTTP 创建查询、跨租户和错科室拒绝、并发重复、版本保护及失败回滚。A-M01-01 隔离复验已通过。按 AGENTS 最新教学节奏，模块教材由 B 集中整合，不阻塞本次。M1-T01 / INV-13，D 仅新增 IdentityService 的 StaffResource 记录、createStaffResource/staffResource/editStaffResource 及私有辅助，独立 Controller/IT。按工作人员嵌套路径创建、读取、按版本修改类别；同一人一个资源 ID，科室从档案联查，跨租户/错科室拒绝。A 已在 A 清单确认 D 使用 V16，A 姓名编辑用 V17。

#### D-M02-02 交 B 核对（2026-12-11）

- [V16](../../backend/medslot-infrastructure/src/main/resources/db/migration/V16__staff_resource.sql) 新增 staff_resource。独立 UUID 主键，(tenant_id,id) 可供后续引用，(tenant_id,staff_id) 唯一且复合外键指向 V14 staff_member，限制删除。既有档案不自动生成资源。一个档案绑定一个稳定资源，避免医生/技师类别变化造成同一人两份容量；本版只记录一个类别，不推导资质。V17 姓名版本与资源版本各自独立。
- [IdentityService](../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/identity/IdentityService.java) 的 lockResourceStaff 先复用 lockAuthority，随后按租户、科室、人员 ID 对工作人员行 FOR SHARE，保持写入期间归属稳定。createStaffResource 用 ON CONFLICT 防重复，editStaffResource 用条件 UPDATE 防覆盖；staffResource 联查档案确定科室。分类变更不换资源 ID，不改变账号、权限或档案。未实现调拨、停用、删除、资质、排班及分配；上线相关生命周期前需与 A 对齐，不能以类别代替资格校验。
- [StaffResourceController](../../backend/medslot-server/src/main/java/com/medslot/server/catalog/StaffResourceController.java) 在 identity profile 暴露 /api/tenants/{tenantId}/departments/{departmentId}/staff/{staffId}/resource，三个路径参数为 UUID，staffId 是工作人员档案 ID。Bearer 会话确定 Actor 和租户，当前仅 ADMIN。单对象 GET 200；POST {"kind":"DOCTOR"} 返回 201 与 Location；PUT {"kind":"TECHNICIAN","expectedVersion":1} 返回 200。kind 必填且仅 DOCTOR 或 TECHNICIAN，PUT 另需正 int64 版本，拒绝额外字段。成功写入均返回完整对象，示例为 PUT 后：
~~~json
{"id":"00000000-0000-0000-0000-000000000004","tenantId":"00000000-0000-0000-0000-000000000001","departmentId":"00000000-0000-0000-0000-000000000002","staffId":"00000000-0000-0000-0000-000000000003","kind":"TECHNICIAN","version":2}
~~~
- 首版 1，每次成功 PUT 含同值写入均加一。参数错误 400；无效/撤销/过期会话 401；跨租户路径或事务内权限失效 403；错科室、工作人员不存在或读取/编辑未绑定资源 404；重复绑定或陈旧版本 409；数据库异常 500。不依赖错误体；无分页、业务过期时间或幂等回执，结果未知先 GET。B 据此核对接口、设计及追踪，C 待发布；模块教材按新节奏集中整合。

#### D-M02-02 验证与门禁

[StaffResourceIT](../../backend/medslot-server/src/test/java/com/medslot/server/catalog/StaffResourceIT.java) 在 Java 21、PG 17.9 随机 schema、随机 HTTP 端口运行。首轮编译发现 editStaff 两侧有两份逐字相同的 D 设备能力实现，已仅去掉重复段并通知 A；第二轮缺路由 404、缺 staff_resource 表，3 失败 1 错误。实现后新增姓名独立及过期验证。沿用上方 D-M02-01 隔离复制步骤，副本中运行：

~~~powershell
./backend/mvnw.cmd -B -ntp -f backend/pom.xml -Ppostgres-it -pl medslot-server -am "-Dit.test=StaffResourceIT,EquipmentCapabilityIT,IdentityIT,DatabaseMigrationIT" "-Dfailsafe.failIfNoSpecifiedTests=false" verify
~~~

21:39:19 退出 0，V1～17 顺序迁移成功，人员资源 5、设备能力 3、身份 18、迁移 8 共 34 项 IT 通过，无失败/错误/跳过。POST 并发 201/409 仅一行，PUT 同版本 200/409 且胜出类别和版本一致；错科室、跨租户同名同码、非法归属、失效会话、旧 Actor 拒绝，姓名编辑不改资源，直接删除已绑定档案及非法类别/版本均被 PG 拒绝。AFTER INSERT/UPDATE 故障注入分别验证无残留、整行不变。与工作区四个相关源码/迁移/测试文件哈希一致。日志 backend/medslot-server/target/d-m02-02-{baseline,red,verify}.log（本地忽略）。未测全仓/MQ/求解器。后端切片通过，接口发布与模块教学待 B，模块2未完。

### D-M02-03 检查室与设备兼容关系（F02-04，VERIFIED 后端切片）
以 V8/V9 的房间、设备 ID 显式配置同租户兼容关系，按房间版本保护，验证关联查询、移除、非法设备、跨租户拒绝、并发竞争、故障回滚。不推断项目支持或完整合法组合。可立即核对契约和编写验收测试，落库前向 A 协调新迁移号及共享方法边界，不依赖 OR-Tools。本轮未实施。

D-M02-03 开工：IN_PROGRESS，M1-T01/F02-04/INV-13。同租户设备按 ID 显式配置，允许跨科室配置兼容而不调拨设备，房间共用 version，空集合表示无兼容设备。最多100项为当前接口上限；无项目支持、占用或完整组合结论。仅新增 RoomEquipment 及查询/替换方法、独立 Controller/IT；已申请迁移编号。

#### D-M02-03 交 B 核对
A 已确认 V18__room_equipment.sql 给 D，V19 留 A。源码为 IdentityService.RoomEquipment / roomEquipment / replaceRoomEquipment，独立 RoomEquipmentController、RoomEquipmentIT。V18 主键 (tenant_id,room_id,equipment_id)，两个同租户复合外键指向房间/设备，反向索引支持后续设备引用核查，既有房间空集不自动推断。

GET、PUT /api/tenants/{tenantId}/departments/{departmentId}/rooms/{id}/compatible-equipment，identity profile、Bearer ADMIN 会话，路径均 UUID。PUT 严格两个字段 {"expectedVersion":1,"equipmentIds":["00000000-0000-0000-0000-000000000001"]}，正 int64 版本、0～100 个不重复 UUID 字符串；空数组清空。GET/PUT 均 200，返回 {"roomId":"00000000-0000-0000-0000-000000000002","version":2,"equipmentIds":["00000000-0000-0000-0000-000000000001"]}，设备按 PG UUID 顺序，单 SQL 一致快照。PUT 成功版本加一（同值亦加一），共用房间名称版本。无分页/独立过期/幂等回执，未知结果 GET 回查。

参数错误400，无效/撤销会话401，跨租户或事务权限失效403，房间归属不匹配/设备不存在或其他租户404，陈旧版本409，数据库异常500；无稳定业务错误体。写事务先锁权威身份，按排序设备行 FOR SHARE 复核租户，然后条件更新房间版本、删除并插入集合，任何异常整体回滚。兼容允许同租户跨科室配置，关系不改变设备归属、不代表当前时间可用、项目支持、替代能力或完整合法组合。删除已引用设备/房间受外键限制。B 请同步接口/设计/追踪，模块教材按最新节奏集中整合。

D-M02-03 后端切片 VERIFIED。Java21、PG17.9，沿用本页隔离复制步骤，实际命令为 Wrapper -B -ntp -f backend/pom.xml -Ppostgres-it -pl medslot-server -am "-Dit.test=RoomEquipmentIT,EquipmentCapabilityIT,StaffResourceIT,IdentityIT,DatabaseMigrationIT" "-Dfailsafe.failIfNoSpecifiedTests=false" verify。2026-12-11 21:45:27 退出0，迁移8、身份19、人员资源5、能力3、兼容3共38 IT通过，无失败/错误/跳过。先跑缺表基线失败，再加入V18验证。日志 backend/medslot-server/target/d-m02-03-{baseline,verify}.log（忽略目录），随机schema/HTTP端口，不清理共享target。RoomEquipmentIT验证空集/配置/清空、格式/重复/版本、未知与外租户设备、错科室、会话撤销及旧Actor、并发200/409及胜出集合，AFTER DELETE故障500后原集合和版本不变。未跑全仓/MQ/OR-Tools，无性能结论。接口发布及模块教学待B；未提交推送。

### D-M02-04 检查项目基础目录（F03-01，VERIFIED 后端切片）
下一项新增同租户检查项目名称、类别、服务说明的权威配置，版本化编辑及有界查询，验证权限/租户、并发、版本与回滚；不包含时长/资源需求/规则DAG。可立即核对契约并编写验收，落库前向A领取新迁移号。本轮未实施。

D-M02-04 开工：IN_PROGRESS，M1-T01/F03-01/INV-13。A清单已分配V20，新增ExamItem及目录方法、独立Controller/IT，其他方法不变。code机构内唯一且不可编辑，名称120、类别码32、服务说明2000字符，允许空说明；限值为当前接口约束。依赖可信ADMIN身份已就绪。验收创建/按ID和code查询/有界列表、并发重复、版本编辑、权限/跨租户、回滚。模块教材按B集中节奏，当前交真实设计与测试。

#### D-M02-04 交 B 核对
V20__exam_item.sql，表 exam_item(id UUID、tenant_id UUID、code varchar32、name varchar120、category_code varchar32、description varchar2000、version bigint默认1)。租户外键、机构内code唯一、(tenant_id,id)唯一、版本正数约束。code/category_code遵循 ^[a-z][a-z0-9-]{1,31}$，名称非空白，说明可空字符串但不可null。类别为机构分类码，当前没有独立分类字典。既有数据不自动生成项目。

IdentityService 的 createExamItem/examItem/examItemByCode/examItems/editExamItem 与独立 ExamItemController，identity profile、Bearer ADMIN。基路径 /api/tenants/{tenantId}/exam-items（tenantId UUID）。POST 严格四字段 {"code":"ct-01","name":"合成CT检查","categoryCode":"imaging","description":"合成服务说明"}，201及Location；GET 基路径返回 items/limit/offset/hasMore，默认50/0，limit1～100、offset0～10000，按code排序，limit+1判下一页，不含total；GET /{id}、/by-code/{code} 返回200。PUT /{id} 严格四字段 {"name":"修改后的合成检查","categoryCode":"radiology","description":"","expectedVersion":1}，版本必须正int64整数，200；拒绝额外字段以免误以为code可改。code和租户不可编辑，不提供删除。

单对象响应示例 {"id":"00000000-0000-0000-0000-000000000001","tenantId":"00000000-0000-0000-0000-000000000002","code":"ct-01","name":"合成CT检查","categoryCode":"imaging","description":"合成服务说明","version":1}。成功PUT版本加一（同值亦增加），未知结果按id/code回查，没有幂等回执或生效时间。本轮版本是资料并发保护，不代替F03-11规则生效/历史机制。

400参数非法、缺失/null/额外字段/分页错误，401会话无效/撤销/过期，403路径跨租户或写入时权限失效，404同租户查不到对象，409同code重复或陈旧版本，500数据库异常，无稳定业务错误体。写入复用lockAuthority后短事务，条件UPDATE防覆盖，PG唯一键防并发重复；未知异常不吞掉。尚无时长/资源需求/规则DAG/任务单或医疗开单能力。B请据最终验证核对接口、设计和追踪，模块教材按新节奏后续统一。

D-M02-04 后端切片 VERIFIED。2026-12-11 21:50:56 隔离Wrapper最终退出0，Java21/PG17.9随机schema和端口。命令同前述隔离步骤，仅 -Dit.test=ExamItemIT,RoomEquipmentIT,EquipmentCapabilityIT,StaffResourceIT,IdentityIT,DatabaseMigrationIT。项目目录4、兼容3、能力3、人员5、身份20、迁移9共44项真实PG/HTTP IT通过，无失败/错误/跳过。ExamItemIT覆盖创建、按码/id、一页一项/下一页、分页错误、字段缺失/非法/超长/额外/小数版本、跨机构读写403和异租户对象404、同码跨租户允许、双HTTP同码201/409、同版编辑200/409及胜出终态、退出/过期/旧Actor拒绝。AFTER INSERT/UPDATE故障500后无残留/整行不变。首次缺路由/缺表基线失败；中间副本遇A测试先于editPatient落盘编译失败，已通知A，再取完整新副本通过。日志 backend/medslot-server/target/d-m02-04-{baseline,verify,final}.log（忽略目录）。未跑全仓/MQ/OR-Tools，不报告性能。接口发布及模块教学待B，模块2未完整交付，无提交推送。

### D-M02-05 检查项目预计服务时长（F03-03，VERIFIED 后端切片）
目标为目录项目配置预计服务时长，明确未配置不可用于调度、单位/有效边界及版本保护；复用可信管理员写入，验证PG/HTTP正常/非法时长/跨租户/并发版本/回滚和旧目录数据保留。只完成预计服务时间，不同时实施准备清理/缓冲/资源需求。可立即核对规格和已有算法时间单位，迁移号开工向A协调；本轮未实施。

D-M02-05 开工 IN_PROGRESS，M1-T01/F03-03/INV-13。A已分配V22。新增ExamItemDuration及读写、独立Controller/IT，不改目录请求响应。整数秒精确配置、正int32边界，仅表示存储范围而非临床/调度上限。null表示未配置，不可据此生成服务区间；当前尚无目录到调度的消费者，不虚报该链路已验证。共用目录version，预计时长与名称等编辑互相使旧版失效。验收真实权限/并发/回滚、旧数据升级和61秒不舍入，适用教学由B后续模块整合。

#### D-M02-05 交 B 核对
V22__exam_item_duration.sql 在exam_item新增 service_duration_seconds integer可null、CHECK >0，无默认值，老项目保持null。IdentityService.ExamItemDuration/examItemDuration/editExamItemDuration，独立ExamItemDurationController和ExamItemDurationIT。目录原有四字段创建及PUT不变，也不清除时长；service-duration独立读写，共用exam_item.version。

identity profile、Bearer ADMIN，GET/PUT /api/tenants/{tenantId}/exam-items/{id}/service-duration，路径UUID。PUT严格两个字段 {"serviceDurationSeconds":61,"expectedVersion":1}，秒数正整数1～2147483647（存储范围），版本正int64，拒绝小数/字符串/null/缺失/额外字段。不能用null清除已配置时长。本版无清除入口；新项目和旧数据可处于未配置，后续调度消费者必须拒绝未配置项目，不得以0或默认值替代。当前消费者未接入，不能据本切片声称真实预约校验已实现。

GET/PUT均200，示例 {"examItemId":"00000000-0000-0000-0000-000000000001","version":2,"serviceDurationSeconds":61}。未配置GET为serviceDurationSeconds:null。无舍入、无5分钟倍数限制；拟定网格DEFAULT仍未批准。成功PUT（含同值）版本加一，目录资料编辑亦使旧时长版本失效。无分页、生效时间或幂等回执，结果未知先GET。此版本仅并发控制，不代替F03-11完整规则版本历史与生效。

400参数错误，401无效/撤销/过期会话，403路径越租户或事务内权限失效，404项目在本租户不存在，409陈旧版本，500数据库异常，无稳定业务错误体。写入先lockAuthority复核身份，再条件UPDATE RETURNING，失败整行回滚。准备/清理/缓冲、资源需求、实际耗时及调度接入尚未实现。B据最终证据核对接口/设计/追踪，教学按模块完成后统一整合。

D-M02-05 后端切片 VERIFIED。2026-12-11 21:56:16，隔离副本 Wrapper -B -ntp -f backend/pom.xml -Ppostgres-it -pl medslot-server -am "-Dit.test=ExamItemDurationIT,ExamItemIT,RoomEquipmentIT,EquipmentCapabilityIT,StaffResourceIT,IdentityIT,DatabaseMigrationIT" "-Dfailsafe.failIfNoSpecifiedTests=false" verify 退出0。Java21/PG17.9，随机schema/HTTP端口，时长4、目录4、兼容3、能力3、人员5、身份20、迁移9共48真实IT通过，无失败/错误/跳过。升级用target21旧目录，核对V22升级所有原字段及version7不变且时长null；边界0/负数/小数/字符串/int32溢出拒绝，61秒保持，正int32上界保存、直接SQL零值拒绝；目录资料和时长共用版本；并发200/409且时长为胜者；AFTER UPDATE异常500后整行不变；匿名/越租户/未知项目/撤销/过期及旧Actor拒绝。首轮新路由404基线2失败1错误，原始日志 backend/medslot-server/target/d-m02-05-{baseline,verify}.log（忽略目录）。未测全仓/MQ/OR-Tools，无调度集成或性能结论；接口发布及模块教学待B，模块2未完整交付，无提交推送。

### D-M02-06 检查室支持检查项目（F02-04，VERIFIED 后端切片）
基于V20项目目录，显式配置检查室支持项目集合，按房间版本保护，查询/替换/清空；验收跨租户/未知项目拒绝、版本冲突、并发集合完整、故障回滚。不推导设备能力匹配或完整合法组合。前置房间/项目已就绪，可立即核对契约，落库前向A协调迁移编号；本轮未实施。

D-M02-06 开工2026-12-12，IN_PROGRESS，M1-T01/F02-04/INV-13。A已分配V24。仅新增RoomExamItems读写、独立Controller/IT；复用ADMIN与事务，房间共用version。同租户项目ID集合显式配置，空集合不支持任何项目，不推导设备/人员合法组合。环境首轮PG拒绝连接、Docker引擎未启动，负责人启动后已启动medslot-a-postgres-1重新验证。真实环境失败作为基线，不冒称业务Fail First已成功执行。

#### D-M02-06 交B核对
V24__room_exam_item.sql，主键(tenant_id,room_id,exam_item_id)，同租户复合外键指向exam_room和exam_item，项目反向索引用于引用检查。旧房间无支持项目，空集不自动赋权。IdentityService新增RoomExamItems/roomExamItems/replaceRoomExamItems，查询单条LEFT JOIN保证集合与版本同快照；写入requireAdmin+lockAuthority，项目排序行锁FOR SHARE后条件更新房间版本、删旧批插，异常整事务回滚。

RoomExamItemsController在identity profile下 GET/PUT /api/tenants/{tenantId}/departments/{departmentId}/rooms/{id}/supported-exam-items。路径UUID、Bearer可信ADMIN；PUT严格字段 {"expectedVersion":1,"examItemIds":["00000000-0000-0000-0000-000000000001"]}，正int64版本、0～100个不重复UUID字符串，[]清空，拒绝缺失/null/额外字段。上限100是当前接口边界。两方法均200，示例 {"roomId":"00000000-0000-0000-0000-000000000002","version":2,"examItemIds":["00000000-0000-0000-0000-000000000001"]}，项目按PG UUID排序。成功PUT含同值均加版本，与房间名称和设备兼容共用版本。

400参数错误，401会话无效/撤销，403非ADMIN/越租户/事务权限失效，404房间不在指定科室或项目未知/异租户，409旧版本，500数据库异常，无稳定业务错误体。无分页、生效时间或幂等回执，结果未知先GET。只配置房间能承接的检查项目，不证明完整设备/人员组合合法或可用，不创建预约占用。接口发布/设计/追踪由B核对，模块教材按最新节奏集中整合。

D-M02-06 后端切片 VERIFIED，2026-12-12 14:23:17 隔离Wrapper最终退出0，PG17.9/Java21、随机schema/HTTP端口。实际命令 -B -ntp -f backend/pom.xml -Ppostgres-it -pl medslot-server -am "-Dit.test=RoomExamItemsIT,ExamItemDurationIT,ExamItemIT,RoomEquipmentIT,StaffResourceIT,EquipmentCapabilityIT,IdentityIT,DatabaseMigrationIT" "-Dfailsafe.failIfNoSpecifiedTests=false" verify。server43+迁移10共53真实IT通过，无失败/错误/跳过，其中新增RoomExamItemsIT3，覆盖空集、配置/清空、非法/重复UUID、未知和异租户项目、复合外键拒绝、错科室、会话撤销/旧Actor拒绝、房间资料版本互斥、双HTTP200/409胜出集合、AFTER DELETE异常500后集合与版本原样保留。环境失败日志 baseline/verify、成功日志 final 均在backend/medslot-server/target/d-m02-06-*.log（忽略目录）；未跑全仓/MQ/求解器。读取A新鉴权后修复旧测试fixture退出后查询tenant准备登录的问题，使用合成测试SQL取得key，未放松生产授权。接口发布/模块教材待B；不宣称完整模块2交付，无提交推送。

### D-M02-07 人员检查与设备操作资质（F02-03，VERIFIED 后端切片）
基于staff_resource、exam_item和equipment显式配置人员可执行项目与设备操作范围，复用人员资源version，不以DOCTOR/TECHNICIAN或名字推断授权。验收同租户关联、集合原子变更、版本竞争、权限拒绝及故障回滚；调度/履约消费者接入另按相应切片验证。依赖现有目录和资源已就绪，可立即核对契约，实施迁移前向A协调编号。本轮未实施。

### D-API-01 开发环境Swagger/OpenAPI（IN_PROGRESS，负责人本轮新增）
先于D-M02-07独立闭环。接springdoc2.10.1（官方兼容Boot3.5），默认关闭、dev专用文档安全链不修改业务鉴权。覆盖现有接口、JsonNode请求显式Schema、Bearer鉴权、错误及业务版本说明，自动导出供C离线读取；B核对业务语义。真实HTTP验证dev文档/UI可读、业务仍401、非dev文档关闭。随后按本轮授权推进人员资质。

D-API-01公共所有权调整2026-12-12：A收到负责人并行授权并登记A-OPENAPI-01唯一维护，D文档草稿与测试已移交A，D停止编辑公共配置。默认关闭/开发profile/线上与离线导出、安全回归由A完成；D负责业务Schema核对。springdoc2.10.1依官方Boot3.5兼容矩阵选择，不另建第二套。
D-M02-07 开工IN_PROGRESS，M1-T01/F02-03/INV-13，V25已由A预留。人员可执行检查与可操作设备两集合同时替换、共用staff_resource.version，未知与异租户ID拒绝、空集不具任何资格，不由职业类别推断。仅配置不声称履约/调度已接入。真实PG/HTTP覆盖正常、权限、并发、跨租户与两集合回滚。

D-API-01草稿历史验证：14:28:53隔离副本退出0，dev UI/JSON及业务匿名401、身份/迁移回归通过；无prod禁用验证，不算A最终接入完成。已通知A接管并完成dev-openapi&&!prod边界、自动导出和所有既有Schema核对。D停止公共文档文件修改，当前V25业务Controller声明OpenAPI请求Schema，交A发布。后续字段、错误/幂等/版本业务解释仍由B维护。

#### D-M02-07 交B及A文档核对
V25__staff_qualification.sql为staff_exam_qualification与staff_equipment_qualification两表，分别以(tenant_id,resource_id,target_id)主键及同租户资源/项目或设备复合外键；无资质记录表示不可执行/操作。IdentityService.staffQualifications使用同一SQL读取两集合和resource.version，replaceStaffQualifications按可信ADMIN/会话、工作人员行锁、目标行锁，版本条件更新后删除插入两集合，同事务提交；未更改人员类别、账号角色、项目目录或设备归属。

identity profile GET/PUT /api/tenants/{tenantId}/departments/{departmentId}/staff/{staffId}/resource/qualifications，路径UUID，staffId为工作人员档案而非resourceId。Bearer ADMIN，非管理员403。PUT严格三个字段 {"expectedVersion":1,"examItemIds":["00000000-0000-0000-0000-000000000001"],"equipmentIds":["00000000-0000-0000-0000-000000000002"]}。版本正int64整数，两个数组必填、各0～100个不重复UUID，空数组清空。成功两者均200，示例 {"resourceId":"00000000-0000-0000-0000-000000000003","version":2,"examItemIds":["00000000-0000-0000-0000-000000000001"],"equipmentIds":["00000000-0000-0000-0000-000000000002"]}。列表按PG UUID排序，共用人员资源类别编辑版本，同值替换也加一。

400非法/重复/缺失/null/额外字段、非整数版本，401会话缺失/撤销，403非ADMIN/跨租户/事务权限失效，404工作人员归属不符、资源未建立或目标未知/异租户，409旧版本，500数据库异常。无稳定错误体、分页、生效/过期或幂等回执，未知结果先GET。当前只配置资质范围，不支持时间有效期/资质审核历史，不替代后续调度和履约权威复核；产品Agent不获修改资格权限。设备范围按具体设备ID，不按名称或类别推断。B核对接口、设计及追踪，A接Schema进统一Swagger，模块教学后续整合。

D-M02-07 后端切片 VERIFIED，2026-12-12 14:32:57隔离Wrapper退出0，Java21/PG17.9随机schema/HTTP端口。命令沿用本页隔离步骤，-Ppostgres-it -pl medslot-server -am "-Dit.test=StaffQualificationsIT,RoomExamItemsIT,ExamItemDurationIT,ExamItemIT,RoomEquipmentIT,StaffResourceIT,EquipmentCapabilityIT,IdentityIT,DatabaseMigrationIT" "-Dfailsafe.failIfNoSpecifiedTests=false" verify。server48+迁移10共58真实IT通过，无失败/错误/跳过，新增资质3项。涵盖完整两集合、空集、旧版、类别编辑使旧资质版本失效、非法重复/缺失/额外/小数版本、外租户项目/SQL复合FK、跨机构、检查人员403、退出及旧Actor拒绝。双HTTP同版200/409且两集合均为胜者；第二集合AFTER DELETE故障500，第一集合删除和resource.version一起回滚。首次编译因Schema不支持maxItems失败，已改ArraySchema及严格请求解析，未虚构业务红灯。日志backend/medslot-server/target/d-m02-07-{verify,final}.log（忽略目录）；未跑全仓/MQ/OR-Tools，不报告调度接入或性能。接口及模块教材待B，统一Swagger待A最终验收，不标模块2完整交付。无提交推送。

### D-M02-08 检查项目资源需求配置（F03-02，VERIFIED 后端切片）
定义项目需要的设备能力、人员类别/资质、检查室及数量，明确未配置不可产生合法候选，复用项目version并保持真实ID/资质关系。验收输入校验、跨租户拒绝、版本竞争、原子更新及回滚。依赖目录/资源/资质已具备，可立即核对规格与资源快照需求，实施前与A协调迁移，不把既有独占资源自动扩大为动态容量。本轮未实施。

D-M02-08 开工IN_PROGRESS，M1-T01/F03-02/INV-13。A已分配V26，仅新增需求方法和Controller/IT，exam_item共用version。设备按能力码/数量、人员按kind/数量、房间数量；能力码尚无独立字典，可先声明需求后配置设备。未配置与显式需求分开，后续快照消费者必须拒绝未配置。数量上限100为当前接口预算，0房间表示不要求房间，设备/人员空数组表示该类不需要；禁止三类全空。设备和人员每项quantity为正数，不代表可重复使用同一独占单元。未实现分配或容量。测试真实PG/HTTP正常、非法输入、跨租户、版本并发和回滚，教学按模块节奏交B。

#### D-M02-08 交B/A核对
V26__exam_resource_requirement.sql新增exam_resource_requirement(tenant_id,exam_item_id,room_quantity)、exam_equipment_need(tenant_id,exam_item_id,capability_code,quantity)、exam_staff_need(tenant_id,exam_item_id,kind,quantity)。主表复合FK指向exam_item，两个子表复合FK指向主表，主键分别是项目/能力码/人员类别的机构内组合；DB数量CHECK及枚举/编码CHECK，服务层限制数组大小、重复和全空。旧项目没有主表行，不能自动当可调度。设备能力是需求条件而非具体设备ID，无独立能力字典FK，无当前匹配设备不妨碍配置，但不能据此宣称有可行候选。

IdentityService.ExamResourceRequirements/examResourceRequirements/replaceExamResourceRequirements。查询用单SQL主表LEFT JOIN加有序子查询，版本及全部需求同一快照；写入lockAuthority后更新exam_item.version、upsert主表、删除/插入子表，失败全回滚。能力列表按capability_code、人员列表按kind排序。数量指所需独立资源单元，不将同一个独占设备/人员重复计数；多能力条目为分别需求，设备要满足所选条目能力，人员还必须具有项目及所操作设备资质。房间须支持项目且满足设备兼容，患者独占仍由预约机制处理，本配置不创建占用。

identity profile Bearer ADMIN，GET/PUT /api/tenants/{tenantId}/exam-items/{id}/resource-requirements，路径UUID。PUT严格四字段示例 {"expectedVersion":1,"roomQuantity":1,"equipment":[{"capabilityCode":"ct","quantity":1}],"staff":[{"kind":"TECHNICIAN","quantity":1}]}。expectedVersion正int64整数，roomQuantity整数0～100，equipment必填数组0～100项且能力码唯一，能力码^[a-z][a-z0-9-]{1,31}$；staff必填数组0～2项且kind唯一（DOCTOR/TECHNICIAN）。每条quantity整数1～100。0房间或空数组显式不要求该类，禁止三类全部为0/空；100为当前接口预算，不是临床上限或动态容量曲线。拒绝null/缺失/额外字段/小数。不能用全空解除配置。

GET/PUT均200，已配置示例 {"examItemId":"00000000-0000-0000-0000-000000000001","version":2,"configured":true,"roomQuantity":1,"equipment":[{"capabilityCode":"ct","quantity":1}],"staff":[{"kind":"TECHNICIAN","quantity":1}]}。未配置返回configured:false、roomQuantity:null和两空数组，消费者必须检查configured，不能仅凭数组判断无需资源。成功PUT含同值亦增共享项目版本，目录/时长编辑会使旧需求版本失效。无分页/生效时间/幂等回执，未知结果先GET；目前没有目录到求解/预约消费者，不能宣称真实候选闸门已接入。

400参数/重复/数量非法，401会话无效/撤销，403非ADMIN/跨租户/权限失效，404本租户项目不存在，409陈旧版本，500数据库异常，无稳定业务错误体。不提供单独容量、配额/消耗型资源、可替代资源优先级、准备清理或完整规则生效历史。B据最终测试维护接口/设计/追踪，A统一生成OpenAPI，模块教材后续整合。

D-M02-08 后端切片 VERIFIED，2026-12-12 14:40:55隔离Wrapper退出0，Java21/PG17.9、随机schema与HTTP端口。命令沿用本页隔离步骤，-Ppostgres-it -pl medslot-server -am "-Dit.test=ExamResourceRequirementsIT,StaffQualificationsIT,RoomExamItemsIT,ExamItemDurationIT,ExamItemIT,RoomEquipmentIT,StaffResourceIT,EquipmentCapabilityIT,IdentityIT,DatabaseMigrationIT" "-Dfailsafe.failIfNoSpecifiedTests=false" verify。server51+迁移10共61真实IT通过，无失败/错误/跳过。新增3项资源需求IT涵盖未配置、完整替换、资料编辑共享版本、数量上下界/非法类别/重复能力/全空/额外字段/小数版本，匿名/越租户/未知项目/退出及旧Actor拒绝，同版双HTTP200/409胜出数量一致；主表AFTER UPDATE与人员子表AFTER INSERT分别故障500后完整配置及项目version不变。源码、Controller、IT及V26与测试副本哈希核对一致。首轮接口未实现基线2失败1错误，中间扩展测试变量重名编译失败已修正，保留日志backend/medslot-server/target/d-m02-08-{baseline,verify,final,final2}.log（忽略目录）。未跑全仓/MQ/OR-Tools，不报告真实调度或性能。接口发布与教材待B，Schema交A统一OpenAPI，模块2未完整交付，无提交推送。

### D-M02-09 检查项目准备与清理占用配置（F03-04，VERIFIED 后端切片）
按设备/人员/房间/患者分别配置准备和清理整数秒，明确0与未配置区别、服务区间与占用偏移，复用项目version；验收精度/非法输入/租户隔离、版本并发、原子回滚，核对已有OffsetAvailability语义但不冒称数据库到调度已集成。既有项目与算法前置已具备，可立即核对契约及测试，落库前向A领取迁移编号；本轮未实施。

2026-12-12 Swagger交接复核：已读取A导出的contracts/http/接口定义.json，qualifications PUT内联必填/去重/100上限正确。资源需求staff maxItems100与服务实际最多2不符；roomQuantity未配置null需nullable；通用version说明独立与实际共享聚合版本不符。已将三处及components.Replace必填补充建议发A/B，未修改公共生成配置，等待A修正再导出。不把A报告的文档测试数累加为D业务成绩。

Swagger差异已关闭：A重新导出后D再次静态读取接口定义.json，确认staff.maxItems=2、roomQuantity nullable=true、configured未配置说明、version共享聚合说明，以及Replace三字段必填全部正确。A专项测试结果由A报告，D本次只声明实际文件核对通过。B/C使用最新contracts/http/接口定义.json。

D-M02-09 开工IN_PROGRESS，M1-T01/F03-04/INV-13，V27已由A分配。仅新增四类准备清理配置及Controller/IT，复用项目version；单位精确整数秒0..int32上界（存储范围），不批准5分钟DEFAULT。四类完整原子替换，0显式不延长服务占用、未配置不当0，查询单SQL一致快照。对应算法fromStart=-before、untilStart=serviceDuration+after，前后区间扩展不改变服务时长；尚无数据库到调度的消费者。验收真实权限/并发/精度/中途失败回滚，教学按模块节奏交B。

#### D-M02-09 交B/A核对
V27__exam_occupation_offset.sql：tenant_id/exam_item_id/resource_kind复合主键，同租户复合FK到exam_item；kind仅EQUIPMENT/STAFF/ROOM/PATIENT，before_seconds/after_seconds非负integer。旧项目无行，不默认生成四个0。IdentityService新增OccupationResourceKind/OccupationOffset/ExamOccupationOffsets及examOccupationOffsets/replaceExamOccupationOffsets，requireAdmin读权限、lockAuthority写事务；单SQL LEFT JOIN保证版本与各行同一快照，存在1～3条的损坏配置显式500不当有效配置。四条完整替换先条件更新项目版本，再删旧插入，任何异常整事务回滚。

identity profile、Bearer ADMIN，GET/PUT /api/tenants/{tenantId}/exam-items/{id}/occupation-offsets，路径UUID。PUT严格expectedVersion正int64整数与offsets数组恰4项，各种类一次；每项严格resourceKind/beforeSeconds/afterSeconds，kind如上，前后秒数整数0～2147483647。示例 {"expectedVersion":1,"offsets":[{"resourceKind":"EQUIPMENT","beforeSeconds":31,"afterSeconds":61},{"resourceKind":"STAFF","beforeSeconds":0,"afterSeconds":0},{"resourceKind":"ROOM","beforeSeconds":31,"afterSeconds":61},{"resourceKind":"PATIENT","beforeSeconds":0,"afterSeconds":0}]}。读写均200，响应为examItemId/version/configured/offsets（offset项同请求），按resourceKind排序；未配置configured:false、offsets:[]，配置后true。显式0表示该类只占服务区间，不能用空数组清除或省略一种类。数量需求为0的类别其偏移仅保存，不凭偏移生成新资源需求。

before表示服务开始前扩展，after表示服务结束后扩展，占用为[start-before,end+after)，不是改变预计服务时长。对OffsetAvailability的精确映射为fromStart=Duration.ofSeconds(-before)，untilStart=serviceDuration+Duration.ofSeconds(after)。本轮仅核对既有算法源码，尚未接入真实目录快照/求解/预约，不声明端到端验证。患者的前后占用由该机构显式配置，不统一假定跟设备相同；秒数上界为存储范围，非临床上限，未批准5分钟网格。实际医疗开始/结束不受配置回写覆盖。

400负数/小数/字符串/null/缺失/额外字段/错类/重复/缺类，401无效会话/撤销，403角色无权/越租户/事务权限失效，404本租户项目不存在，409旧版本，500数据库或损坏配置异常，无稳定业务错误体。成功含同值替换亦增加项目共享version，目录/时长/资源需求编辑也使旧配置版本失效。无分页、生效时间、独立历史或幂等回执，未知结果先GET。B核对接口/设计/追踪，A统一OpenAPI导出，模块教材后续集中整合。

D-M02-09 后端切片 VERIFIED。2026-12-12 14:53:05隔离Wrapper退出0，Java21/PG17.9随机schema/HTTP端口。按本页隔离复制步骤运行 -Ppostgres-it -pl medslot-server -am "-Dit.test=ExamOccupationOffsetsIT,ExamResourceRequirementsIT,StaffQualificationsIT,RoomExamItemsIT,ExamItemDurationIT,ExamItemIT,RoomEquipmentIT,StaffResourceIT,EquipmentCapabilityIT,IdentityIT,DatabaseMigrationIT" "-Dfailsafe.failIfNoSpecifiedTests=false" verify。server55+迁移10共65真实IT通过，无失败/错误/跳过，新增占用配置3项。覆盖未配置、四类完整配置、31秒/61秒精确保存及患者0偏移、目录共享版本冲突、非法负数/小数版本/缺类/重复类、匿名/越租户/未知项目/撤销及旧Actor拒绝；同版本双HTTP200/409且胜者偏移一致；插入STAFF触发异常500后完整旧集合和项目version不变。首轮基线及中间轮因测试泛型集合set编译错误失败，修复ArrayList<Object>后上述验证通过，不编造接口404红灯。日志backend/medslot-server/target/d-m02-09-{baseline,verify,final}.log（忽略目录）。源码/Controller/IT/V27与副本哈希核对。未跑全仓/MQ/OR-Tools及数据库到调度消费者，不报告端到端预约或性能。接口与教材待B，Schema交A统一导出，模块2未完整交付，无提交推送。

### D-M02-10 固定可配置缓冲（F03-05，NOT_STARTED，暂缓）
下一项先核对DEFAULT/ADR有效状态及固定缓冲具体影响哪些资源、位于服务前后还是占用尾部，不自行设临床默认值或批准未确认决策；目标为明确配置与未配置区别、与准备清理分离、共享项目版本，验收精确时间/越权/并发/回滚。可立即做规格和现有算法契约核对，正式实现需确认具体语义已在授权范围，并向A领取迁移号。本轮未实施。

2026-12-12 负责人要求加大任务粒度。因固定缓冲语义仍未确认（ADR-005 PROPOSED），D-M02-10 暂缓；当前先执行不依赖该未决语义的 D-M02-11。A 已占用 V28/V29，并后续占用 V31（患者改密限流）与 V32（认证安全事件）；D-M02-11 使用 V30。D-M02-10 若恢复实现，必须从当前最高 V32 之后重新领取迁移号，不能复用 V30。

### D-M02-11 人员资源停用联动与可分配性闸门（F02-02/F02-08 局部，VERIFIED 后端切片）
A-M01-11 已提供 `staff_member.active` 启停及会话撤销，但 D 的 `staff_resource`、资质配置与分配身份尚未随人员档案停用；A 任务单已明确该联合缺口。本任务把“工作人员档案停用”与“可调度人员资源不可新分配”接成同一权威生命周期，不重做账号启停，也不把登录账号当作资源。

范围：V30 用触发器在 `staff_member.active` 或 `department_id` 变化时推进其 `staff_resource.version`，让既有资源缓存/快照能感知生命周期变化；`StaffResource` 与 `StaffQualifications` 响应增加派生的 `assignable`（= 档案存在且 active）；资源创建/类别编辑/资质写入在事务内复核人员档案 active，停用返回 409；读接口仍返回资源及其资质，但明确 `assignable=false`，不删除历史配置。

验收：真实 PG/HTTP 覆盖正常—停用—重启用、停用后资源读仍 200 但不可分配、所有资源/资质写 409、旧版本冲突、资源版本触发推进、直接 SQL 同值不重复推进、跨租户/撤销会话/旧 Actor、触发器故障整笔回滚；不实现设备/房间运营状态、排班、删除/调拨、实际分配，调度消费者接入另按后续切片验证。V30 只属于 D，不改 A 的身份/账号/工作人员启停实现。

#### D-M02-11 交 B/A 核对（2026-12-12）
V30__staff_resource_lifecycle.sql 在本次开工时最高 V29 之后使用 V30：`staff_member.active` 或 `department_id` 实际变化时，AFTER UPDATE 触发器推进对应 `staff_resource.version`；同值不推进，无资源行无副作用，不删除资源/资质/账号。A 的 `setStaffActive` 仍在同一事务撤销账号会话；D 不改 A 的启停/角色/患者账号实现。A 后续已占用 V31/V32，接续者需在含这两个迁移的当前工作区重跑本切片后再宣称全绿。

IdentityService 的 `StaffResource` 增加派生 `assignable`，`StaffQualifications` 增加派生 `assignable`；`staffResource` 读显式 `requireAdmin`，`lockResourceStaff` 先锁档案并读取 active：不存在 404，停用 409；创建/类别编辑/资质替换均走该闸门。停用后 GET 资源/资质仍 200，返回历史及 `assignable=false`；写返回 409。`assignable` 不写库、不能由 PUT 直接改；资源版本随档案 active/科室变化推进，供后续缓存/快照失效。

接口路径不变：GET/POST/PUT `/api/tenants/{tenantId}/departments/{departmentId}/staff/{staffId}/resource`，GET/PUT `.../resource/qualifications`。响应示例：资源 `{"id":"...","tenantId":"...","departmentId":"...","staffId":"...","kind":"TECHNICIAN","assignable":true,"version":2}`；资质 `{"resourceId":"...","assignable":true,"version":2,"examItemIds":[],"equipmentIds":[]}`。OpenAPI 由 D 自有 `CatalogOpenApiDocumentation` 补充说明，不改 A 公共配置；`contracts/http/接口定义.json` 已由真实 OpenApiIT 重新导出。

验证：Java21.0.7/PG17.9，真实 PG/HTTP，随机 schema/端口；`d-m02-11-final3.log` 退出0，server 71 项 IT + infrastructure 10 项 IT，0 失败/错误/跳过；V1–V30 迁移成功。新增生命周期覆盖：停用/启用、停用后 GET 200 但 `assignable=false`、资源/资质写 409、停用档案不能建资源、旧版本 409、同值 active 不重复推进、退出/旧 Actor 拒绝、OpenAPI schema 说明。Fail First 在 V30 前实测 `expected: 2 but was: 1`，保留真实基线；未跑全仓/MQ/solver/性能。完整证据见[验证记录](../验证记录/D-M02-11-人员资源生命周期与可分配性.md)。B 请更新 F02-02/F02-08 局部追踪、设计/架构和 OpenAPI 业务语义；C 读取最新 OpenAPI。仍不宣称完整 F02-02/F02-08 或模块2，未提交推送。

### D-M02-12 检查项目依赖与最小间隔规则（F03-06/F03-07，NOT_STARTED，候选）
把“前置检查 + 最小间隔”做成同一张项目边表：`exam_item_dependency(tenant_id, exam_item_id, prerequisite_exam_item_id, min_gap_seconds)`，同一项目完整替换前置集合，按 `exam_item.version` 做并发保护；服务在租户锁内做全图 DFS/Kahn 拒环，拒绝自依赖、重复、跨租户/未知前置和负间隔；GET/PUT 嵌套在 `/api/tenants/{tenantId}/exam-items/{id}/dependencies`。验收真实 PG/HTTP 的 DAG/环、陈旧版本、并发一边胜出、故障回滚、清空集合和 OpenAPI；不接求解器/预约消费者。当前 A 已占 V31/V32，D 下一迁移号从 V33 起并由 A 开工前确认，不预占；D-M02-10 固定缓冲仍等待负责人确认语义。可先做规格/算法契约核对，落库前再领编号。

## 2026-12-12任务结束反馈格式

按AGENTS第8节固定五项：业务结果、关键实现、工程文档（文件及实际写入内容）、交付门禁（含真实测试结果）、风险与下一步（含下一ID/任务/验收及等待条件）。不另列重复栏目，不省略验证或手动环境帮助。

### 2026-12-12 接续复核及D-M02-12开工
已阅读交接摘要，对照V30、生命周期服务/测试与证据：范围限制和未消费链路的结论基本准确，未将旧81IT成绩当当前结果。A已确认V30现有协议；V33被A-M01-19预留，与摘要建议不同，本轮领取V34。发现D旧目录/能力/兼容/时长读取仅比租户缺服务层requireAdmin，已补各自D方法，不改A身份方法。文档追踪滞后、未建立消费链路仍为真实缺口，交B同步。OR-Tools故障不影响本任务，也不假定已解决。
D-M02-12 IN_PROGRESS，M1-T01/F03-06/F03-07/INV-13：完整前置集合+精确最小间隔+租户全图拒环作为一个业务切片，版本与目录共用。租户权威锁内整体修改并Kahn拒环，防止不同项目并发各写一条而合成环。非法输入400、未知前置404、环或旧版409，失败保留原边与版本。含真实权限/并发/回滚与生成OpenAPI，不建立任务单或调度消费者。

#### D-M02-12 设计与交接
V34__exam_item_dependency.sql，边表tenant_id/exam_item_id/prerequisite_exam_item_id/min_gap_seconds，复合主键、两侧同租户项目FK、自依赖CHECK、非负int32间隔CHECK和前置反向索引。前置项目服务结束后至少间隔min_gap_seconds，本项目才可开始；0允许紧接。只是项目规则，不新增患者任务，也不代表任务单依赖/求解/预约消费已经实现。空集合为无前置，不设置configured标志。

IdentityService.examDependencies单SQL一致快照读取有序边和项目version；replaceExamDependencies先验证最多100条、无重复/自依赖/负间隔，再lockAuthority租户锁串行化所有同租户图变更，复核前置项目、条件更新目标version、替换边，读取全图Kahn拒环（O(V+E)）。环返回409并回滚版本及边；SQL外键不能单独拒绝多节点环，正式写入必须走服务。未知目标/前置404，其他租户路径403，重复/自依赖/格式400。不同目标项目的并发反向边也只有一方提交，避免各自局部检查漏环。

GET/PUT /api/tenants/{tenantId}/exam-items/{id}/dependencies，identity profile、Bearer ADMIN。PUT严格 {"expectedVersion":1,"prerequisites":[{"prerequisiteExamItemId":"00000000-0000-0000-0000-000000000001","minGapSeconds":61}]}，版本正int64、前置数组必填0～100项，UUID唯一，间隔整数0～2147483647；空数组清空。两者均200，响应examItemId/version/prerequisites，按前置UUID排序。成功含同值替换均加项目共享版本，旧版本409；未知写入结果先GET，无回执幂等、分页或生效历史。缺失/null/额外字段/小数拒绝400；会话无效401、权限失败403、数据库异常500。不扩展409为错误体协议。

OpenAPI请求唯一命名ExamDependenciesReplace与ExamDependencyInput，注解明确间隔起止及环/版本语义，CatalogOpenApiIT实际生成检查。交B整合设计/追踪/进度及模块教材，不再让B手写逐端点联调页。本轮同时修补D六个旧读方法服务层requireAdmin，测试退出后直接调用拒绝，不降低HTTP权限。A身份/账号方法不变。

D-M02-12 后端切片 VERIFIED，实测19:28:24退出0，server70+迁移10共80真实IT全部通过。包括当前V31/V32、V30生命周期、依赖3项及文档断言。生成OpenAPI41路径68操作，发布前全源码/迁移/配置与测试副本哈希一致、旧路径无缺失。证据[交接复核与检查依赖规则](../验证记录/D-M02-12-交接复核与检查依赖规则.md)，含真实命令/基线/设计与边界。交B更新追踪、设计、进度及后续模块教材，C可读生成JSON。未提交推送，不标模块2完整交付。

### D-M02-13 资源工作日历与休息配置（F02-06，NOT_STARTED）
按设备/房间/人员资源建立有界日期的开放与休息区间配置、查询及版本保护，明确半开精确区间/时区、休息必须落在开放范围、人员停用语义；作为完整工作日历业务切片一起实现，不按API拆散。验收真实PG/HTTP的区间边界、租户/角色、并发替换、回滚与OpenAPI。现有资源前置可用，可立即核对规则和契约，迁移编号开工向A领取。维护事故、预约占用和完整可用性消费者仍按对应依赖接入。本轮未实施。

D-M02-13 开工IN_PROGRESS，M1-T01/F02-06/INV-13，V35已由A确认。按设备/房间/staff_resource ID和具体日期完整配置开放/休息，IANA时区首次固定，不静默改时区；半开精确UTC区间、当地日界内、微秒精度，休息须在单个开放区间内，分别不重叠。同资源多日和资料共用version；未配置不当全天开放，显式空集合关闭。按一个当地日有界读取，不做每周递归模板；跨日班次拆分。工作人员停用保留日历读取但写409。测试真实PG/HTTP三类资源/区间/DST/权限/并发/回滚和生成OpenAPI，不宣称预约或维护消费者已接入。

D-M02-13 后端切片 VERIFIED：19:40:04完整相关回归server75+迁移10共85项IT无失败/错误/跳过；19:43:02修正Schema上限后文档专项4IT通过，不重复累计。证据[资源工作日历与休息配置](../验证记录/D-M02-13-资源工作日历与休息配置.md)，包含V35、事务/日界/时区规则、真实命令、数据库约束、失败与限制。资源共享版本、微秒精度、23/25小时DST、跨租户/非管理员、人员停用、并发与中途回滚均实测。已生成D独立真实JSON（target/d-m02-13-openapi.json），当前公共最新JSON发布等待A-M01-21账号功能最终回归，A明确要求暂缓共享写入，D不覆盖旧快照。B接设计/追踪/进度及后续模块教材，不标整个模块完整。未提交推送。

### D-M02-14 设备/房间运营状态与维护窗口（F02-07/F02-08，NOT_STARTED）
目标统一设备、房间的运营状态与维护区间，版本保护、权限、边界和事务原子性，明确停止新分配及既有预约影响的恢复入口。可立即核对规格和现有资源/日历契约；正式实现前与A对齐事故/预约影响边界及迁移编号，不能用状态CRUD冒充真实分配闸门或自动取消承诺。本轮未实施。

### 2026-12-12规格复核与剩余任务粒度调整
负责人要求严格依照交付书和手册、加快模块2、停止过细拆分。重新完整阅读后确认模块2包括F02十三项/F03十二项，旧D01～09按单配置推进导致轮次过多；后续按完整业务能力合并实现/测试/文档，不新增设备类型平台、规则DSL、重复审计系统等规格外内容。现有资料/资质/需求/日历只属已验证配置底座，不能当整个模块完成。
D-M02-14 IN_PROGRESS，M1-T01/F02-07/F02-08局部及C1前置：合并三类资源运营状态、维护窗口、同事务分配校验。V36由A分配；资源恢复按交付书AVAILABLE→UNAVAILABLE/MAINTENANCE→RECOVERY_PENDING→AVAILABLE，授权ADMIN确认。复用日历、staff.active、共享版本/租户锁，不创建第二套预约/事故系统。A确认无正式预约/事故接口，本轮真实PG验证闸门与合成本地副作用同事务，未来A预约接入仍需正式占用/配额/冲突验收，不虚报既有承诺恢复。
剩余按业务能力组织：①合法组合与替代（F02-09/10，消费既有能力/资质/兼容而非按名替代）；②容量单元/消耗/配额与占用（F02-05/11/12/13，C1权威扣减和三类占用随A正式交易/履约闭环）；③规则版本、生效/历史、预约边界和合法任务单（F03-08～12，含授权及不可变规则引用）。固定缓冲F03-05仍需确认ADR-005语义，不自行批准DEFAULT。工程追踪及模块教学由B同步，模块不在这些真实门禁未过前标完成。

D-M02-14 后端切片 VERIFIED：19:58:01退出0，server81+迁移10共91真实IT通过，无失败/错误/跳过。5项新安全测试含运营恢复、开放休息/维护半开边界、维护删除异常、同事务回调异常、多资源全部先验、人员停用、跨租户SQL外键、撤销权限及停机竞争；首轮探针未隔离失败已按资源修正，未调整生产安全逻辑迎合测试。19:58:10文档专项5IT通过（不重复累计），发布前生产源码/迁移/配置与快照一致、旧路由无遗漏，OpenAPI46路径74操作已更新，D13日历发布等待解除。证据[规格复核与资源安全可用性](../验证记录/D-M02-14-规格复核与资源安全可用性.md)，含用户要求的粒度分析、规格对应、V36、事务边界、真实命令与限制。B接进度/设计/追踪及模块教材，正式预约/事故接入仍待A相应业务阶段，不标整个模块2或C1通过；未提交推送。

### D-M02-15 合法资源组合与替代（F02-09/F02-10，NOT_STARTED）
把显式合法组合、设备/人员替代关系和同租户资格/能力校验一起作为完整业务能力，消费项目需求、人员资质、房间支持/兼容、资源安全与日历，不按名称猜替代，不把两两关系当完整组合。目标含配置/查询、权威校验、版本、权限、并发、回滚和实际OpenAPI。前置资源目录与安全闸门已具备，可立即核对规格及组合契约；实施前向A领取迁移号，正式预约/求解消费者仍按其业务阶段补端到端验收。本轮未实施。
2026-12-12必要配套补充：当前业务缺少就会出具体错误的小功能，可随批直接实现；复用已有机制、最小完整方案、必要验证、达标即停。错误→机制→验证→停止条件并入现有范围记录，不单独扩平台或另开微任务；轻量不降安全/一致性。详见交付书范围准入2.1。

D-M02-15 开工IN_PROGRESS，M1-T01/F02-09/F02-10，按最新6.1可控批次执行。范围仅项目级合法组合、显式单向设备/人员替代与实际权威校验；A已分配V37。必要反例：只比名称/类型会放入无能力设备，只看两两关系会漏数量或人员资质，只返回事务外布尔会被后续停用穿透。复用项目共享version、能力/资质/需求/兼容、日历、D14同事务闸门，新增GET/PUT resource-policy两接口及关系表；不加权限角色/通用配置平台/自动替代推荐，也不把机构许可当用户同意。替代绑定具体组合、方向明确，不反向/传递推断；执行多个替代后仍重验完整组合。停止条件为配置/校验/事务/真实PG测试和生成文档闭环，不延伸正式预约/求解/配额。

D-M02-15 后端批次 VERIFIED：20:30:42隔离Wrapper退出0，server89+迁移10共99真实IT通过，无失败/错误/跳过。新ResourcePolicyIT7项含策略/清空、同名不同设备分类但能力合法、数量和二分图匹配、定向替代、精确资源/患者占用编译、资质/房间兼容变更重验、当前状态阻断、缺时长拒绝、同源业务回调回滚、策略子表插入故障整体回滚、并发一胜、权限/租户/SQL外键。基线真实404、初步与最终日志不重复计数。证据[合法资源组合与替代](../验证记录/D-M02-15-合法资源组合与替代.md)，含范围准入、V37、算法反例、边界和真实命令。OpenAPI47路径76操作，实际生成后核对生产快照一致且旧路由保留；C可直接读取机器契约，B接设计/追踪/进度与后续模块教学。正式患者/订单/配额/占用/幂等/确认仍待A主线，不标模块或C1全部通过，无提交推送。

### D-M02-16 合法待检查任务单与不可变规则引用（F03-11/F03-12，VERIFIED，后端批次）
围绕正式预约必需的可信任务集合与规则引用，合并授权录入/查询、同租户患者与项目校验、规则版本绑定、不可擅删检查及必要失败/并发保护，形成A可消费的权威输入；不扩展临床开单、诊疗或通用规则平台。现有患者身份/项目/资源策略前置已具备，可开始规格与契约核对；正式表设计需先对齐A-M04-01的任务单/规则版本输入及领取迁移号。V38已由A分配、消费契约已对齐；负责人接受决策014后的实施和验证见下方记录，不追加外围功能。

D-M02-16 2026-12-13开工IN_PROGRESS：已重新读取AGENTS、交付书/手册、计划/进度/架构/评测/教学及A/D记录，确认现无正式任务单表。A已分配V38__exam_order_rule_snapshot.sql，明确必需order/item/ruleRef/digest/源版本/格式版本和同源短事务消费契约。A同时指出规则生效时刻、后继发布对旧任务/Plan/Hold影响属于未决安全政策，不能由协调自动批准。已提出[决策014](../架构决策/决策014-任务单规则生效与存量引用.md)，推荐立即发布生效、未确认旧引用须授权刷新且保留检查集合、已确认预约保留历史并始终重验当前资源安全。状态PROPOSED待负责人确认；未修改产品代码、未执行V38、未运行功能测试，不标已实现或模块2完成。此为AGENTS1.3/6要求的重大业务/安全边界确认，不是普通实施步骤新增审批；确认后在同批完成录入/查询/不可变版本绑定/必要修订及真实测试，不无限拆任务。

D-M02-16 2026-12-13恢复实施：负责人明确回复采用，决策014已标ACCEPTED。V38及六张不可变历史表、规则立即发布/历史、固定任务单ID录入/读取、保留检查集合的规则刷新和内部同源事务消费已落代码。管理HTTP全ADMIN；消费复用A原lockSessionIdentity锁内重验真实身份，ADMIN或PATIENT本人订单，未改公共安全/A方法。A已确认接入形式符合需求，最终签名/权限/外层回滚证据待交。首轮6业务、后续12专项通过；首次相关回归发现测试构造全零资源需求被已有正确校验拒绝，已改成合法但不同的草稿需求反例，未放宽生产规则。正执行补充测试及最终回归，暂不标VERIFIED；无提交推送。

D-M02-16 最终VERIFIED：2026-12-13 15:28:30最新隔离Wrapper退出0，DatabaseMigrationIT10+server100共110真实PG/HTTP/文档IT，无失败/错误/跳过，健康4单测另计。ExamOrderIT10项含冻结规则不读草稿、新发布冲突、保留检查刷新/历史、重复项前置/混合版本成环、整单及修订回滚、并发一胜、固定orderId查询与重复409、真实患者本人/越权/撤销/租户/外键、同源外层事务回滚。实际生成OpenAPI3.0.1，52路径82操作，发布前139份源码/测试/迁移/配置集合及hash一致，旧路由/方法全保留。证据[合法任务单与不可变规则引用](../验证记录/D-M02-16-合法任务单与不可变规则引用.md)，含实际命令/失败及修复/Java事务契约。管理HTTP全ADMIN，消费真实身份锁内重验且允许患者本人，不改A身份方法/公共安全；A已认可接入形式，正式Plan/占用/配额/幂等/确认及历史预约消费仍待A端到端接入。B接工程资料与模块教材，C可读最新机器契约但未做前端联调；不标整个模块2/C1完成，OR-Tools未运行/未解决，无提交推送。

### D-M02-17 模块2剩余配置合并收尾与交易交接（VERIFIED，配置及交易输入门）
按业务能力收尾，不再把日期、提前期、取消、改约、候补分别派成微任务。批次核对并补齐F03-08～10的项目预约边界/取消改约条件/候补资格期限顺序，以及F02-05/11/12尚缺的固定容量单元、简化消耗与每日/预留配额定义；各规则纳入已接受的发布快照和版本契约，复用既有角色/事务，不建通用配置平台。实施前逐条依据交付书及实际源码固定最小接口/表清单、向A领后续迁移号并对齐权威扣减归属。验收为授权配置、不可变规则发布/任务引用、权限/版本/并发/回滚及真实PG/HTTP/OpenAPI，完成配置底座即停止。正式配额扣减/释放/转换、预占/正式占用/现场usage查询及维护影响既有预约进入事故，须A模块4/6及事故业务真实产物后联合验收，不用空列表或本地探针冒充完成。F03-05固定缓冲仍待ADR005负责人确认，不阻塞独立配置，也不自行批准。D16验证完成后可立即开始独立部分；C1/实际履约整体验收等待A相应权威交易/事实接口，模块教材等待B统一整合。

D-M02-17 开工IN_PROGRESS：复核交付书F02-05/11/12、F03-08～10、4.2与范围准入，A分配V39。范围为显式预约边界/取消改约/候补配置、稳定物理容量单元、简化消耗定义与项目用量、稳定业务日配额桶；错误反例为未配置当无限、草稿穿透已发布规则、改容量重编号、改配额重置已使用量。复用角色/租户锁/项目共享版本与发布快照；新增配置GET/PUT、消耗定义POST/GET及内部校验，仍只限ADMIN管理。只存普通/预留两个明确不重叠额度，total=两者之和，配置不执行预留转换或实际扣减。容量只增不减/单元身份保留，消耗初始定义不覆盖，配额只增不减且业务日/时区固定，避免在A账本未接入前无依据释放旧事实。不建余额/预约/usage第二套状态，无固定缓冲/候补算法/公平默认批准；停止于真实配置、冻结规则消费、权限/并发/回滚和OpenAPI验收并交A/B/C。

D-M02-17 最终配置批次VERIFIED：V39新增五表及快照格式升级，6路径10操作均ADMIN。稳定容量单元、不可覆盖的消耗初始定义/项目用量、业务日普通+预留桶和显式预约/取消改约/候补规则已交付；格式2冻结bookingPolicy/consumableNeeds，格式1历史保留，完整新交易门缺配置拒绝，不能当无限。112项真实业务IT通过；宽回归唯一nullable文档断言失败已修复，最新专项15:54:45退出0，8文档IT和HTTP消耗纵向链路通过；宽回归及专项按testcase去重120IT、未解决失败0，另13单测通过，不累加重复轮次，不把宽回归退出1冒充0。真实升级暴露触发器search_path问题已按TG_TABLE_SCHEMA修复；无历史迁移重写。146源码/测试/迁移/配置与最终副本hash一致，实际导出OpenAPI3.0.1共58路径92操作、旧路由/方法保留。证据[模块2配置收尾与交易交接](../验证记录/D-M02-17-模块2配置收尾与交易交接.md)含实际命令、原始失败、签名/锁序及限制。A接同源交易扣减/释放/转换/幂等与事实，B接追踪/设计/教材，C接新机器契约；没有正式占用/余额/usage假数据，也无前端联调或提交推送。模块2配置底座收尾，不再追加外围微功能，完整模块仍待A实际交易/履约/事故、B教材及未批准ADR005适用内容。

### D-M03-01 权威检索快照与精确SQL基线（模块3 F04/C2，IN_PROGRESS）

【方案区 · 方案D】

**r4执行说明（2026-12-14）**：方案D已在[§9.6.1](../项目设计/权威检索快照与精确SQL基线.md#phase3)补齐版本键、预留守恒、时间判交、风险分页的公式、建议算法和预期反例。执行D沿用现有上下文，按§9.1～9.7整批推进；有实际证据可调整等价实现并记录，不得改变已接受的安全、一致性和验收语义。

**2026-12-14 历史派发 D-M03-01 r4 阶段III。后续复核和当前派发见本页开头D-M03-02。** [详细方案§9](../项目设计/权威检索快照与精确SQL基线.md#phase3)。模块3 F04-06～12、直接依赖F06-04/05/11/12和F08-01～08/12子集，C1/C2、C3现场安全、C4事务事件。单一执行D承担关联身份、预约、履约、迁移与集成，无需等待A。

- r3核查：V40及内部交易已落地，定向有PASS；三轮完整回归均失败，不能用跨轮汇总关闭门禁。WSL2回跳尚缺直接证据。方案D未复跑，不改历史执行区，未集中审查。
- **先执行§9.1及对应红测，随后直接推进§9.2～9.7**：定位规则选择异常、版本摘要和键全覆盖、回执优先、来源完整性及真实回归。不得放宽时间、版本或权限。保持原r3内部预占与到期保护。
- **2026-12-14负责人已明确采纳[ADR002 r4限定决策](../架构决策/决策002-预约提交协议.md#phase3)**，执行D在同一批完成：确认与到期竞争、本人签到、分派检查人员开始/完成、实际使用与消耗、进度及受影响任务、全来源精确复读、故障和回归。授权包含本批必要迁移及隔离PG集成。开写前查全部目录与预留后登记新号；不改V40，不新增生产路由或权限。
- 交付：追加原D-M03-01证据和执行区，给B源码、迁移、验证和限制。以§9.7整单对账、竞争两种胜序、独立约束和同一源码完整回归为门禁。后续D-M03-02已在本页开头单独派发。

**2026-12-14 历史派发 r3 阶段II，以下r2仅作阶段I历史。** [详细设计 §8](../项目设计/权威检索快照与精确SQL基线.md#phase2)。模块3 F04-06～12，衔接M1的F06-02/03/05/06/11/12内部预占子集，C2依赖C1。沿用本ID和执行区，无需另等A。已核对r2实际源码及最终日志79+6+15+7+60，未复跑、未集中审查。阶段I只验证配置。

- 同批先做II读侧：响应预算反例修复、批量精确扣除unit/患者/usage及数量过滤、完整多项固定安排复核、真实PG参数关系差分与配置接口回归。输入为明确标记的测试事实，生产不接假源。执行D负责domain、infrastructure/availability、必要身份复用、测试和证据。读侧通过后直接推进下列写侧，不在中途交回。
- 2026-12-14负责人已明确采纳[ADR002 r3限定决策](../架构决策/决策002-预约提交协议.md#phase2)，II写侧与读侧一并派发。由同一执行D完成内部多项Hold、预留/过期、回执、Outbox/Timer、版本和同快照复读，含原A关联实现；表和锁序按§8，迁移开工先查两线及全目录登记。限隔离PG交易基线，无生产入口/权限扩展。不得拿诊断输出创建Hold。
- 验收与停止详见§8.6～8.7。追加原D-M03-01验证记录及执行区，分列读侧与写侧。本批以预占前、提交后、到期未回收、回收后四次复读和数据库终态联合验收。下一步仍为D-M03-01，方案D核对后将确认与过期竞争、履约usage、真实来源接入按完整业务目标合并设计，阶段III尚未开放。下方旧派发状态不得覆盖本条。

- 2026-12-14职责切换：本会话为方案D，只维护本区及设计/必要契约；旧下一项不是派单，本区r2才是当前实施依据。旧D01～D17证据保留，不补造历史方案，不预填集中审查通过。
- 方案位置与修订：[权威检索快照与精确SQL基线](../项目设计/权威检索快照与精确SQL基线.md) r2。已核对D17源码/V35～V39及原日志、B模块2唯一设计与已整合教材、旧Exact/Offset/Combination/PatientCombination/SingleExamTimeVerifier、A尚无正式占用/余额/usage产物。本轮无新业务测试。
- 业务结果/里程碑：模块3/F04/C2、M2；真实PG一致配置快照、精确SQL配置起点域和一个ADMIN只读诊断入口。合并合法组合/替代/unit、日历/维护/偏移、预算完整性、权限、PG差分/并发及OpenAPI为同批，复用旧B1-S01～06，不重建已有算法/C4机制。
- 派发状态：**部分可执行**。立即实施r2§2～5独立配置读取、候选域和§6对应测试，返回CONFIGURATION_ONLY/UNKNOWN；没有A来源时仍有可核对的配置域，不停全部工作。不得开放患者HTTP/生产READY事实适配、生成Plan或宣称可预约。
- 关键决定：同连接RR READ ONLY短快照，无租户写锁，计算在事务外；固定表组批量读取、range_agg差集、每资源偏移和闭起点交集；独立校验患者完整占用偏移。冻结发布与当前资源安全分开，草稿版本不等同规则失效。缺源/超预算不得默认为空闲或全域无解。
- 文件归属：D可增加availability包、Controller/独立Schema/测试，当前阶段IdentityService只增只读入口，不做无关身份重构；直接必要的原A关联缺口由方案D补明确派发后同一执行者处理。pom如需infrastructure→domain依赖由执行D最小接入；必要索引先EXPLAIN、核对实际最大号及两线预留并在执行区登记，r2无新业务表/预占编号。
- 同功能关联/解锁：负责人已授权方案D/执行D一并处理当前功能直接必需的原A侧能力，不再等A会话或依赖通话。r2§7阶段I立即可执行；阶段II权威读写生产者/生命周期/余额/usage/版本等由方案D补详细设计，重大未决语义由负责人确认后同一执行者实施；阶段III真实集成通过才可READY。当前不能只建空表、伪余额或适配壳宣称来源完成。
- 验收：r2§6逐场景真实PG/HTTP、只读拒写、RR并发屏障、SQL/Java差分和独立端点验证。缺A事实的联合测试NOT RUN；缺policy/quota不当无限；单点起点/DST/跨日halo必须正确。预算/异常/数据契约/回归及停止条件按r2，不得降低。
- 下一步：执行D完成r2独立范围并交证据；方案D补齐本批关联权威事实闭环及必要决策提案，再修订派发同执行者集成，再设计同语义BitSet阶段，不自动领取整个缓存/求解平台。无需等总协调逐批审批。

【执行区 · 执行D】

- 采用版本/状态：按方案区 r2 实施**阶段I**（配置快照/精确SQL独立范围）。任务整体仍IN_PROGRESS；阶段II权威事实闭环、阶段III完整可用性集成未派发、未实施；不标F04/C2/模块3完整交付。
- 实际结果：新增真实PG单连接显式REPEATABLE READ+READ ONLY短快照入口（同连接核验可信身份/ADMIN/transaction_timestamp；拒绝加入活动事务；写探针被拒），批量读取任务单精确修订/冻结格式1/2规则/资源能力资质兼容日历维护容量unit消耗配额定义；SQL `range_agg`/`tstzmultirange` 精确差集基线；事务外有界组合/显式定向替代/稳定unit映射/每资源及患者完整占用偏移闭起点域/本地日期切片(DST、微秒、跨日halo)/配额业务日诊断/全维度预算与响应裁剪。返回 `coverage=CONFIGURATION_ONLY`、`status=UNKNOWN`，五类权威来源MISSING并附范围，不生成availableSlots/Plan/Hold/成功预约字段。
- 源码/契约：domain `OffsetAvailability`（公开闭区间交集）、`SingleExamTimeVerifier`（患者完整占用偏移独立校验）；infrastructure `availability` 包（`CombinationLegality`、`AvailabilitySnapshot`/`AvailabilitySnapshotReader`、`ConfigurationIntervalBaseline`、`ResourceSearchService`、请求/预算/响应模型）、`IdentityService.withReadOnlySnapshot` 只读入口、`ResourcePolicySupport` 复用D15纯校验、infrastructure pom最小依赖；server `com.medslot.server.availability` Controller/Configuration/独立OpenAPI定制器与 `application.yml` 预算配置；`ApiDocumentation` 仅对本功能路径/ResourceSearch* Schema最小豁免；`contracts/http/接口定义.json` 真实重新生成并复制（3.0.1，59路径93操作，旧58/92全保留，17个ResourceSearch* Schema）。无新迁移/表/索引，未预占编号。
- 验证：基线真实失败（接口404，日志 `d-m03-01-baseline.log`）。最终隔离副本综合回归命令见[验证记录](../验证记录/D-M03-01-权威检索快照与精确SQL基线.md)，退出码0/BUILD SUCCESS；domain79、infrastructure单测6+IT15、server单测7+IT60全部PASS，无失败/错误/跳过。覆盖真实PG/HTTP权限/租户/未知/400/409/503、只读拒写、RR并发屏障、SQL/Java差分seed=20261214 1000组及1000组独立端点/微秒oracle、跨日halo/DST/单点/半开边界/非整分钟、多能力匹配/资质与状态反例/联合替代拒绝反向传递、容量unit与父安全、缺policy/format1/缺quota/消耗配额/空OPEN、各预算维度与响应裁剪、固定表组查询计数1映射与2000映射一致、EXPLAIN(ANALYZE,BUFFERS)记录、相关ResourcePolicy/Calendar/Safety/Order/BookingResource/CatalogOpenApi/OpenApi/迁移回归。为当前真实时钟越过旧日期，仅将 `BookingResourceIT` 夹具日期由2026-12-14/15更新为2030-02-14/15，断言未放宽，原失败日志保留；OpenAPI最终真实生成文件见 `contracts/http/接口定义.json`。
- 偏差/未完成：实现中发现并修复读取范围参数顺序缺陷、预算截止统一诊断、替代子集稳定序与历史OpenAPI定制器对POST状态码覆盖；未改变阶段I算法/预算/UNKNOWN语义。阶段II/III、Allocation/患者占用/actual usage/库存及配额余额生产者与联合断言、BitSet/Redis/CP-SAT、Plan/Hold/写入、前端联调、MQ/OR-Tools、ADR002/003/005均NOT RUN/未批准，等待方案D补阶段II详细设计及负责人确认必要决策；不等待A软件通话。
- 交接：B据验证记录维护设计/进度/追踪/教材；C可按真实生成的OpenAPI接入只读诊断端点（生成≠联调通过）；未提交或推送，未领取下一任务/编号。

- **2026-12-14 r3 阶段II执行结果（后端切片 VERIFIED，整体任务仍 IN_PROGRESS 待阶段III）**：
  - 采用版本：方案区 r3 §8.1–8.7 与负责人确认的 ADR-002 r3 限定决策；迁移编号经核对两线清单与全目录后唯一登记为 **`V40__booking_hold_and_balances.sql`**。
  - 读侧（§8.1–8.2）：修复 `ResourceSearchService.enforceResponseBudget` 最小合法主体超限仍返回 200 缺陷（短路计数字节流 + 最终 UTF-8 长度复核超限走 503 + 末端计算单调时钟检查），同步 503 OpenAPI 注解与 `ResourceSearchOpenApiIT`；新增 `AvailabilityFacts`、`UnitAvailabilityBaseline`（PG 参数化 `tstzmultirange` 按 unit 精确差集 + Java `ExactAvailability` 参考）、`InternalAvailabilityEvaluator`（库存与普通配额过滤、时间域与数量过滤分离）、`FixedScheduleVerifier`（DAG/偏移/联合库存配额/STALE/UNKNOWN 独立复核），并在 `AvailabilitySnapshotReader` 补读 `exam_order_dependency`。
  - 写侧（§8.3–8.5）：落地 V40 9 张权威表（`booking_hold`、`hold_item`、`resource_allocation`、`stock_balance`、`quota_balance`、`stock_reservation`、`quota_reservation`、`operation_receipt`、`occupancy_day_version`）、GiST 排斥约束、有限半开区间 CHECK、V39→V40 零余额回填与 `TG_TABLE_SCHEMA` 新建触发器；`IdentityService` 增最小内部回调（复用 `lockSessionIdentity` 强制 PATIENT 本人、同事务返回 `ResolvedResourceSelection` + `BookingConfiguration` 及系统回收锁 tenant）；新增纯 Java 隔离交易服务 `com.medslot.infrastructure.booking.*`（`CanonicalHoldPlan`、`HoldEventEnvelope`、`InternalBookingHoldService`、`HoldExpiryService`、`AuthorityFactsReader`），复用 `TransactionalOutbox` 与 `DurableTimer`，不注册任何生产写入口或定时 Bean，公开 `resource-search` 仍 `CONFIGURATION_ONLY / UNKNOWN`。
  - 验证与证据：完整命令、红测、EXPLAIN、四状态数据库终态、耗时与原始日志见[验证记录 §8](../验证记录/D-M03-01-权威检索快照与精确SQL基线.md)。红测 `d-m03-01-r3-read-baseline.log` 退出码 1；读侧 `UnitAvailabilityAndVerifierIT`（3 项含 seed=20261214 1000 组 PG/Java 差分）与 `ResourceSearchIT`（8 项）+ `ResourceSearchOpenApiIT`（1 项）PASS；V40 迁移 `DatabaseMigrationIT`（12 项）PASS；写侧与四状态联合 `BookingHoldAndExpiryIT`（4 项）PASS；综合回归 + OpenAPI 专项按类/方法去重：domain 79、infra 单测 6 + PG IT 36（含 `TransactionalOutboxIT 1`、`DurableTimerIT 12`）、server 单测 7 + PG/HTTP/OpenAPI IT 61 全部通过（如实保留 3 轮宽回归中 WSL2 Docker `clock_timestamp()` 微秒抖动触发 `ExamOrderSupport.latest` Conflict 的原始日志，未放宽生产 SQL）。真实导出 `contracts/http/接口定义.json`（3.0.1，59 路径 93 操作，503 语义已更新）。
  - 交接与停止：交 B 更新追踪/设计/进度与后续模块 3 教材；C 可读更新后 `contracts/http/接口定义.json`（无新写接口）；阶段III（确认与过期竞争、履约 `actual_usage`、真实来源全接通）尚未派发，停止等待方案 D 下一批设计；未提交或推送。

- **2026-12-14 r4 阶段III执行结果（后端切片 VERIFIED，同一源码单次完整回归 EXIT_CODE=0；整体模块待 B 教学及后续 D-M03-02）**：
  - 采用版本：方案区 r4 §9.1–9.7 与负责人确认的 ADR-002 r4 限定决策；前向增量迁移登记为 **`V41__appointment_fulfillment_and_actual_usage.sql`**（未改历史 V40）。
  - §9.1 修复：`ExamOrderSupport.latest` 与 `AvailabilitySnapshotReader.read` 先选最高 `source_version` 并通过 `WITH tick AS MATERIALIZED (SELECT clock_timestamp() AS sampled_at)` 判定，遇未来 `effective_at` 仅事务内复采一次后抛出 `IdentityService.ClockUncertain`（读侧映射 HTTP 503），绝不静默回退旧版本；实测在真实回归中 4 次捕获 WSL2/Hyper-V 容器时钟回跳（175.6ms～629.3ms）。`CanonicalHoldPlan` 升级 v2 全版本向量摘要并保留 v1 兼容；`InternalBookingHoldService` 改为回执优先重放、严格键集合相等校验及直读真实 `actual_usage`/`usage_subject_version`。
  - §9.2–9.6 实施：落地 V41（`booking_hold` `CONFIRMED` 扩展、`appointment`、`exam_task`、`actual_usage` 含 GiST 与 `immutable_closed_actual_usage` 触发器、`stock_reservation`/`quota_reservation` `consumed_at` 双 NULL 活跃索引、`operation_receipt` 扩展、`usage_subject_version`）；新增隔离 PG 内部服务 `InternalAppointmentConfirmService`（单决策点、自身 Hold 排除、数量守恒）、`InternalFulfillmentService`（`checkIn`/`start`/`complete`/进度查询、`EXAM_STAFF` 授权、清理保护尾段）、`DelayImpactDetector`（≤100 游标分页、去重、幂等 `AT_RISK`）；`AuthorityFactsReader` 移除测试供应器，同一 RR 快照批量读取全部 5 类真实权威来源并校验余额覆盖完整性。未注册 Spring Bean，未开放生产预约写 HTTP 入口，公开 `resource-search` 保持 `CONFIGURATION_ONLY / UNKNOWN`。
  - 验证与 OpenAPI：同一源码版本单次完整 18 类回归（`d-m03-01-r4-final-regression-clean.log`）退出码 0 / `BUILD SUCCESS`（耗时 `05:42`）：`medslot-domain` 79/79、`medslot-infrastructure` 单测 6/6 + PG IT 41/41（含 `AppointmentFulfillmentAndRetrievalIT` 4/4、`BookingHoldAndExpiryIT` 4/4、`DatabaseMigrationIT` 13/13）、`medslot-server` IT 61/61，总计 **187/187 PASS**，0 Failures/Errors/Skipped。同步导出 [contracts/http/接口定义.json](../../contracts/http/接口定义.json)（3.0.1，59 路径 93 操作，503 说明已含 `规则生效时钟不可判定`）。详证见 [验证记录 阶段III](../验证记录/D-M03-01-权威检索快照与精确SQL基线.md)。
  - 交接与停止：交 B 更新追踪/设计/进度与模块教材；C 可读更新后 OpenAPI（无新写接口）；未提交或推送，停止等待方案 D 核对结果及下一批 `D-M03-02` 设计。

以下为2026-12-13登记的历史候选说明，实施以本方案区r2和链接设计为准。

复用原B1窗口/组合/偏移/独立校验及历史证据，读取本轮真实资源/资格/兼容/日历/发布规则/容量与配额定义，建立有界、同租户、版本一致的检索输入和精确SQL基线，再进入Bitmap/求解优化，不重写已完成算法。验收为真实PG/HTTP的合法组合与连续占用窗口、时区/跨日/版本/权限及完整性说明，缺少正式占用/实际usage/库存或配额余额权威来源必须明确UNKNOWN/未就绪，不能缺表当空闲或裁剪无解当全局无解。独立配置读取/日历候选与契约核对可开始；正式预约冲突/余额/履约事实按r2同功能关联阶段由统一执行者闭环后验收。必要迁移开写前核对实际号及任务预留并登记，不预占编号。OR-Tools原生失败是后续求解依赖，保留历史，当前SQL不受其阻塞。

2026-12-14 r2组织修订：依据负责人本会话指令，撤销跨会话通话/等待A确认或实现的人员前置，当前功能关联后端由方案D统一设计、执行D一并落地；详细执行范围以设计§7阶段表为准。未改历史执行证据，未把待设计阶段或PROPOSED ADR自动标可执行，无业务编码或新测试。
