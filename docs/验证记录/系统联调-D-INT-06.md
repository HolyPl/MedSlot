# 系统联调验证记录 · D-INT-06 r1「系统安全、故障降级与最终回归收尾」

- **日期**：2026-12-29
- **批次**：`D-INT-06 r1`（模块 11 前全系统业务联调**最终收口批次**）
- **环境**：复用隔离库 `ms_int_20261229_int01`（`schema=medslot`，Flyway V1～V62 全绿）与同一正式 `medslot-server` JAR；**未停删共享 PG/Redis/MQ 容器**，仅通过一次性隔离应用进程切换开关或指向不可达本地端口验证降级；**零 DeepSeek/付费模型调用**，**零生产源码改动**。
- **收口结论**：**`154/154` `/api` 操作全部真实 `PASS` + `13/13` 基础设施项全部 `PASS`（总计 `167/168`，仅 `UI/Frontend` 因仓库无 Vue 工程维持 `NOT_RUN` 交 C）；P0/P1 清零，已修 P2 复核持续生效，满足进入模块 11 前置门禁**（等待方案 D 最终审查与负责人确认，未自动启动模块 11）。

## 1. 五组收尾实测结果

| 组 | 测试内容 | 关键实证 | 证据日志 |
|---|---|---|---|
| **组 1** 三态开关与生产文档关闭 | 默认态 / 只读态 / 错配守卫 / 仅 `identity` | 默认态（`101/139 diff=[]`）三路由全 `404`；只读态（`108/148 diff=[]`）执行路由 `404`；错配守卫（`ro=false, exec=true`）维持 `101/139 diff=[]`、执行路由 `404`；生产态关文档 `/v3/api-docs=403`、`/swagger-ui/index.html=403`、`/actuator/health={"status":"UP","groups":["liveness","readiness"]}`（无内部地址/细节），`env`/`beans`/`metrics` 均 `401`。 | `01-g1-switches.log` |
| **组 2** 跨角色多租户安全、审计与脱敏 | 租户 B 双角色 + 同租户四角色 + `traceId` + 脱敏扫描 | 租户 B ADMIN / 患者访问租户 A 10 类敏感路径（预约/候补/事故/工单/通知/Agent/执行/观测/审计）**20/20** 全 `403/404` 且零业务字段泄漏；同租户四角色越权抽检 **10/10** 全 `403`；`GET /auth-events` 返回 10 条、非法参数 `limit=999` 与 `traceId=not-a-uuid` 返回 `400`；跨租户 `traceId` 查询租户 A=1 / 租户 B=0；API 响应与服务日志正则脱敏扫描 `api_leaks=0, server_log_pattern_hits=0`。 | `02-g2-security.log`, `server-int06-full.log` |
| **组 3** 依赖故障降级与容错恢复 | Redis / MQ / PG 不可达 + 观测关闭 | **Redis 不可达（`16399`）**：`redis=DEGRADED`、`pg=UP`，核心预约 `dc0d0851-...` 正常 `CONFIRMED`，突发 `POST /plans` 触发本机双桶 **9 次 `429 RATE_LIMITED Retry-After=2`**。**MQ 不可达（`45699`）**：`rabbitmq=DEGRADED`、`redis=UP`，预约 `91cf1ce4-...` 正常提交，现场 PG 扫描兜底送达通知 **`notification_job=DONE`、`mq_inbox=0`（`MQ=0, PG补偿=1`）**；后续切回真实 MQ 后 Outbox 补发并经 `inbox_event` 去重，终态 `notif_cnt=1` 零重通知。**PG 不可达（`55499`）**：`exit_code=1`（`Connection refused` fail-fast 启动保护，绝不伪造成功；写入期 503 拒写见既有 `OverloadGuard01E2EIT.isolatedPostgresConnectionFailureCannotCreateHoldOrReceipt`）。**观测关闭**：`summary=404`、`events=404`，预约 `6bb386cd-...` 正常 `CONFIRMED`。 | `03-g3-degradation.log`, `05b-g5-pg-audit.log` |
| **组 4** 高成本限流与关键链路保护 | `POST /plans` 突发 + 并发 `confirm` | 正常全开态（Redis `16379`）14 并发突发 `POST /plans` 触发 **11 次 `429 RATE_LIMITED Retry-After=1`**，同时既有 `POST /holds/{id}/confirm` **`201`** 成功提交（预约 `04baa488-...`），证明 Redis 高成本门绝不阻断关键确认链路。 | `04-g4-ratelimit.log` |
| **组 5** 全系统最终回归与收口 | 全开正常配置复跑主链 + PG/MQ 审计 | 冷启 `pg=UP / redis=UP / mq=UP`（复核 **`INT-01-02`**）；运行中捕获 5 条隔离队列（复核 **`INT-01-03`**）：`ro`、`exp`、`wl`、`inc`、`notice` 全 `0` 积压；主链预约 `dd165ec2-...` 经真实 MQ 自动送达 `APPOINTMENT_CONFIRMED`（`inbox_cnt=1`、`notif_cnt=1`、`operation_receipt`: `CREATE_HOLD=1 / CONFIRM=1`、`dupCommits=0`）；全局 `notification_job`: `DONE=102, SUPPRESSED=19, DEAD=0`；Flyway 最新 `V62 success=t`；端口 `18080` 已清空，PG/Redis/MQ 三基础容器 `healthy`。 | `05-run-all.log`, `05b-g5-pg-audit.log`, `05c-g5-mq-queues.log` |

## 2. 模块 11 前全系统联调总收口汇总表（`D-INT-01`～`06`）

| 批次 | 范围 | 新增 `/api` 覆盖 | 累计 `/api` | 基础设施项 | 缺陷结果 | 审查状态 |
|---|---|---:|---:|---|---|---|
| `D-INT-01 r1` | 整服冷启动、两租户隔离与首次预约 | 43 | 43 / 154 | 3（`health`/`api-docs`/`MQ`） | 0 P0 / 0 P1；记录 2 P2 源码 + 1 文档观察（`INT-01-01/02/03`） | 有限通过（02 阶段 A 闭环） |
| `D-INT-02 r1` | 01 整改 + 资源配置/组合求解/交易/Linux CP-SAT | 64 | 107 / 154 | 1（Linux Docker OR-Tools 9.15） | **已修复 `INT-01-01/02/03`**；0 新 P0/P1/P2 | 审查通过 |
| `D-INT-03 r1` | 取消、原子改约、候补与通知联动 | 11 | 118 / 154 | — | 0 P0 / 0 P1 / 0 新 P2 | 审查通过 |
| `D-INT-04 r1` | 现场履约、事故恢复与多方审批（Docker CP-SAT） | 23 | 141 / 154 | — | 0 P0 / 0 P1 / 0 新 P2 | 审查通过 |
| `D-INT-05 r1` | AI Agent 协商、偏好与显式授权交易 | 13 | **154 / 154** | — | 0 P0 / 0 P1 / 0 新 P2 | 审查通过 |
| `D-INT-06 r1` | 安全矩阵、开关/文档关闭、故障降级与终态收口 | 0（回归） | **154 / 154** | **9**（三态/关文档/降级/限流/安全/回归） | 0 P0 / 0 P1 / 0 新 P2 | 执行完成，待最终审查 |

- **总计（[系统联调接口覆盖.csv](系统联调接口覆盖.csv)）**：总行 **`168`** — `/api` **`154/154 PASS`（`0 NOT_RUN`）**、`INFRA` **`13/13 PASS`**、`UI/Frontend` **`1 NOT_RUN`**（交 C）。
- **已修复历史 P2**：`INT-01-01`（`backend/README.md` `InitializeTenant` 前置 `install` 说明）、`INT-01-02`（`HighCostAdmission.redisStatus()` 冷启探活 `UP`）、`INT-01-03`（`IncidentConfiguration` `medslot.incident.mq-namespace` 五队列全隔离）。
- **已知边界与未验项**：
  1. 前端 UI：仓库无 Vue 工程，记 `UI/Frontend NOT_RUN` 交 C；
  2. 收费大模型：联调全期使用本地 `agent/.venv` 确定性提取器，未调用 DeepSeek 或任何付费模型；
  3. 性能压测与容量评测：留待模块 11 正式派发后执行，本批**未启动模块 11**；
  4. 原始证据目录：`backend/.verify-logs/d-int-06/`（含 `01-g1-switches.log`, `02-g2-security.log`, `03-g3-degradation.log`, `04-g4-ratelimit.log`, `05-run-all.log`, `05b-g5-pg-audit.log`, `05c-g5-mq-queues.log`, `g3-state.json`, `g5-state.json` 及各隔离进程日志）。
