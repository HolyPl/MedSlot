# D-M03-02 验证记录：多资源 BitSet 时间索引与精确回源

- **批次与依据**：`D-M03-02 r1`（`M2-T01`、`F04-02～12`、`F22-03`、`C2`，关联上一批 `C1`/`C3` 现场安全整改）。依据 [多资源BitSet时间索引与精确回源.md](../项目设计/多资源BitSet时间索引与精确回源.md) §1～§6 与 [Agent-D任务清单.md](../任务与需求/Agent-D任务清单.md) 当前方案区。
- **日期与环境**：2026-12-14；JDK `21.0.7`、Windows 10、12 CPUs、JVM MaxHeap `8176 MiB`、PostgreSQL 17.9（Docker `medslot-a-postgres-1` 独立随机 schema）。
- **范围守卫**：请求内不可变 JVM BitSet 算法、同快照精确回源、§2 整改与 R2 性能实验。无新迁移/表、无新生产 HTTP 写接口、无 Redis/跨请求缓存/全局 SingleFlight/CP-SAT；公开 `POST /api/tenants/{tenantId}/resource-search` 保持 `CONFIGURATION_ONLY / UNKNOWN`（OpenAPI `3.0.1`，59 paths / 93 operations 不变）。

## 1. 上一批（r4）§2 必要整改与验证证据

| 整改项 | 修改源码位置 | 验证方式与结果 |
|---|---|---|
| `InternalFulfillmentService.start` 补全当前安全与日历重验 | `InternalFulfillmentService.java`（`start` + `verifyCurrentSafetyRelationsAndQuotaDay`） | 补齐冻结设备能力、房间项目支持、房间-设备兼容、人员项目/设备资质、PG `OPEN - BREAK` `tstzmultirange` 包含判定及配额业务日边界校验。`BitSetIndexAndRemediationIT` 撤设备能力后 `start` 拒绝（`RESOURCE_CONFLICT`）且 0 `actual_usage`。 |
| `InternalFulfillmentService` / `InternalAppointmentConfirmService` 先授权再查回执 | `InternalFulfillmentService.java`（`checkIn`/`start`/`complete`）、`InternalAppointmentConfirmService.java` | 先锁目标并核验患者本人或分派检查人员权限，再查 `operation_receipt`。`patientB` 携带 `patientA` 同 `idempotencyKey` 重放 `confirm`/`checkIn` 均被 `UNAUTHORIZED` 拒绝。 |
| `InternalAppointmentConfirmService` 双向精确行集合校验与 DAG 前驱核对 | `InternalAppointmentConfirmService.java`（§4b） | 对比服务端重建与锁定 `hold_item`/`resource_allocation` 双向集合相等，核对同科可执行人员及 V38 DAG 前驱间隔。篡改 `resource_allocation.span` 后确认拒绝且原 Hold 仍为 `HELD`。 |
| `DelayImpactDetector` 单 SQL `UNION` 与来源绑定键集分页 | `DelayImpactDetector.java` | 改为单条 PG 两路半开交叠 `UNION` 去重 + `(service_end, task_id::text)` 严格键集分页 `LIMIT pageSize + 1`（≤100）；`PageCursor` 绑定 `(sourceTaskId, sourceTaskVersion, detectionCutoff)`，拒绝陈旧游标。 |
| 真实双连接 `Confirm` vs `Expire` 锁竞争证据 | `BitSetIndexAndRemediationIT.java` | 双线程独立连接 + `CountDownLatch` 屏障 + 第三连接查询 `pg_blocking_pids(pid)`，日志 `LOCK_CONTENTION_EVIDENCE: confirmWon=true expireOutcome=NOOP pg_blocking_pids_observed=true`。 |

## 2. D-M03-02 核心算法与独立正确性验证（§4 & §5.1）

- **纯 Java 领域层**：[BitSetTimeGrid.java](../../backend/medslot-domain/src/main/java/com/medslot/domain/availability/BitSetTimeGrid.java)
  - 统一绝对微秒时间轴（`ε = 1µs`，拒绝亚微秒纳秒，`floorDiv`/`ceilDiv` 处理负 `j0` halo）。
  - §4.2 连续 k 算法三实现（`consecutiveKBruteForce`、`consecutiveKSlidingWindow`、`consecutiveKRunJump`）。
  - §4.3 `ALL / MAY` 双位图投影（`DualStartMask` 含逻辑长度与 FNV-1a 字数组完整性校验和）、不确定格单调游标精确补查与 1µs 相邻闭区间归并。
- **基础设施编排层**：[BitSetAvailabilityEvaluator.java](../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/availability/BitSetAvailabilityEvaluator.java) 与 [InternalAvailabilityEvaluator.java](../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/availability/InternalAvailabilityEvaluator.java)（提取 `StartDomainStrategy` 最小策略接口，100% 复用组合枚举、替代、unit 展开、本地日切片与库存/配额过滤）。
  - 请求内快照私有缓存，32 MiB 内存预算与校验和检测；触发超限或位图损坏时最多 1 次同快照无额外 SQL 精确回源。
  - **实现中捕获的真实缺陷与修复**：在 R2 多日场景 `MEDIUM_LOW_5M` 中，正确性门禁捕获 `deriveSubjectStartRanges` 未先归并相邻 `freeWindows` 导致跨午夜可行起点漏解（`missing micros = 331955100496`）；修复为先用 `ExactAvailability.findWindows` 归并相邻空闲段再扣偏移后，全部场景误差归零（`err=0`）。
- **独立正确性验证结果**：
  - `BitSetTimeGridTest`（`medslot-domain`，4/4 PASS，`0.28s`）：
    - `N=1..10` 全位串 × 全 `(p, q)` 穷举（>50,000 组）：暴力 = 滑窗 = 跳段 100% 一致。
    - 10,500 组随机位图（seed=`20261216`，含 `N=0,1,63,64,65,127,128,129,276,288,300,2016`）：100% 一致。
    - 2,200 组微秒小域独立点 oracle（seed=`20261217`，`window ≤ 512µs`，`Δ ∈ {1,3,7,64}µs`）：逐格 `ALL ⊆ truth ⊆ MAY`，精确补查后对称差为 0。
    - 单微秒起点（`09:02:00.000001Z`）、DST 23h（276 格）/25h（300 格）及位图损坏检测全部通过。
  - `BitSetIndexAndRemediationIT`（`medslot-infrastructure`，3/3 PASS，`24.87s`，日志 `d-m03-02-bitset-remediation.log`）：
    - V41 全生命周期（`PRE_HOLD -> HELD -> CONFIRMED -> IN_SERVICE -> COMPLETED`）每阶段 `InternalAvailabilityEvaluator` 与 `BitSetAvailabilityEvaluator` 结果完全一致；注入位图损坏与 16B 内存上限均正确触发有界精确回源且对称差为 0。

## 3. 阶段性 R2 性能实验结果（§5.2）

- **实验入口与日志**：`R2BitSetBenchmarkIT`（显式 `-Dit.test=R2BitSetBenchmarkIT` 执行，不混入日常回归），日志 `backend/medslot-server/target/d-m03-02-r2-benchmark.log`，`EXIT_CODE=0`（耗时 `56.5s`），seed=`20261215`。
- **正确性硬门槛**：全部 8 组纯计算场景与真实 PG 组 B/C/D 对称差均为 **`0`（`err=0`）**。

### 3.1 纯计算对照（同只读快照：C Java 精确区间 vs D JVM BitSet 双位图+精确补查 vs E 保守网格下界）

| 场景 | 样本 n | 映射数 | 天数 | 阻塞/日 | C P50 / P95 / P99 (ms) | D P50 / P95 / P99 (ms) | D 建图 / 位交补查 (ms) | D 不确定格占比 | E P50 / P95 (ms) | 同语义 C/D (P50) |
|---|---:|---:|---:|---:|---|---|---|---:|---|---:|
| `SMALL_LOW_5M` | 600 | 8 | 1 | 2 | 0.038 / 0.071 / 0.124 | 0.094 / 0.174 / 0.301 | 0.027 / 0.064 | 2.3% | 0.009 / 0.020 | 0.40x |
| `SMALL_HIGH_5M` | 600 | 8 | 1 | 24 | 0.086 / 0.144 / 0.239 | 0.275 / 0.426 / 0.531 | 0.041 / 0.229 | 57.4% | 0.014 / 0.031 | 0.31x |
| `SMALL_LOW_1M` | 300 | 8 | 1 | 2 | 0.031 / 0.042 / 0.055 | 0.151 / 0.221 / 0.277 | 0.021 / 0.102 | 0.7% | 0.012 / 0.017 | 0.20x |
| `SMALL_LOW_15M` | 300 | 8 | 1 | 2 | 0.028 / 0.039 / 0.044 | 0.115 / 0.162 / 0.195 | 0.018 / 0.076 | 9.5% | 0.006 / 0.010 | 0.24x |
| `MEDIUM_LOW_5M` | 300 | 128 | 3 | 2 | 0.296 / 0.405 / 0.525 | 1.322 / 1.862 / 2.441 | 0.019 / 1.219 | 3.6% | 0.043 / 0.080 | 0.22x |
| `MEDIUM_HIGH_5M` | 300 | 128 | 3 | 24 | 1.680 / 2.232 / 2.919 | 3.395 / 4.319 / 5.196 | 0.081 / 3.389 | 60.1% | 0.202 / 0.254 | 0.49x |
| `STRESS_LOW_5M` | 90 | 1024 | 7 | 2 | 4.760 / 7.824 / 10.259 | 17.740 / 24.418 / 35.640 | 0.029 / 18.223 | 3.0% | 0.571 / 0.832 | 0.27x |
| `STRESS_HIGH_5M` | 90 | 1024 | 7 | 24 | 32.142 / 35.178 / 51.972 | 63.254 / 70.625 / 113.965 | 0.182 / 63.847 | 61.4% | 3.537 / 4.566 | 0.51x |

### 3.2 真实 PG 端到端对照（隔离 V41 表，Δ=5m，每组 n=60，先验 B==C==D）

| 并发 | B (批量 SQL `computeSql`) P50 / P95 / QPS | C (`computeJava` + 精确) P50 / P95 / QPS | D (`computeJava` + BitSet 双位图+补查) P50 / P95 / QPS | 同语义 B/D | 同语义 C/D |
|---:|---|---|---|---:|---:|
| conc=1 | 82.45ms / 86.69ms / 12.1 | 74.27ms / 81.87ms / 13.4 | 72.93ms / 76.37ms / 13.7 | **1.13x** | 1.02x |
| conc=4 | 82.72ms / 92.15ms / 47.7 | 73.69ms / 78.26ms / 54.0 | 72.76ms / 81.82ms / 54.2 | **1.14x** | 1.01x |

### 3.3 如实性能结论与退化分析

1. **纯计算侧 D 慢于 C（0.20x～0.51x）**：原因明确且可量化——(a) `BitSetTimeGrid.intersectAndRecover` 在每次映射交集时都调用了 `verifyIntegrity()` 重算字数组哈希，引入额外开销；(b) 在 2～24 段/日规模下，Java 双指针精确区间交集本身极快（`0.038ms～32ms`），而高碎片非网格场景下 `uncertain` 格占比达 `57.4%～61.4%`，仍需执行大量精确补查并叠加 BitSet 克隆与归并成本。
2. **E（纯保守网格下界）显著快于 C（4x～9x）**：证明位运算本身吞吐高，但 E 丢失微秒非网格解，不能替代 D 作为同语义加速依据。
3. **真实 PG 端到端侧 D 略快于 B（1.13x～1.14x），与 C 基本持平（1.01x～1.02x）**：主要收益来自 `computeJava` 省去了 `UnitAvailabilityBaseline.computeSql` 的 `unnest` 数组参数 SQL 往返（约 8～10ms），而单请求 PG 快照读取（~72ms）远大于 < 0.2ms 的内存计算耗时；因此**请求内现建 JVM BitSet 在当前单请求 PG I/O 主导场景下不构成显著端到端加速**，后续 `D-M03-03` 是否引入跨请求版本化投影/Redis Bitmap 须基于减少 PG 读取与高复用热点场景重新评估，不预设收益。

## 4. 综合回归与 OpenAPI 核对

- **OpenAPI 核对**：`OpenApiIT` 实际导出 `backend/medslot-server/target/openapi-d-m03-02-check.json`，与 [contracts/http/接口定义.json](../../contracts/http/接口定义.json) 一致（`3.0.1`、`59 paths`、`93 operations`，无新增生产写入口，`resource-search` 仍为 `CONFIGURATION_ONLY / UNKNOWN`）。
- **宽回归执行记录（保留原始失败，不跨轮拼接）**：
  - **定向验证（均 `EXIT_CODE=0`）**：
    - `medslot-domain` 全量单测：`83 / 83 PASS`（含 `BitSetTimeGridTest` 4/4）。
    - `BitSetIndexAndRemediationIT`：`3 / 3 PASS`（`d-m03-02-bitset-remediation.log`）。
    - `R2BitSetBenchmarkIT`：`1 / 1 PASS`（`d-m03-02-r2-benchmark.log`，`err=0`）。
  - **19 类全量宽回归轮 1**（`backend/medslot-server/target/d-m03-02-final-regression.log`，耗时 `06:05`，`EXIT_CODE=1`）：
    - `medslot-domain`：`83 / 83 PASS`
    - `medslot-infrastructure`：单测 `6 / 6` + PG IT `44 / 44 PASS`（含 `BitSetIndexAndRemediationIT` 3/3、`AppointmentFulfillmentAndRetrievalIT` 4/4、`BookingHoldAndExpiryIT` 4/4、`DatabaseMigrationIT` 13/13）
    - `medslot-server`：单测 `7 / 7` + IT `60 / 61 PASS`，唯一失败为 `ResourceSearchIT.sqlFailureReturns503AndNeverBecomesEmptyReady`（预期 200 实得 503，因 WSL2 时钟回跳触发 `ClockUncertain`）。
  - **19 类全量宽回归轮 2**（`backend/medslot-server/target/d-m03-02-final-regression-clean.log`，耗时 `03:53`，`EXIT_CODE=1`）：
    - `medslot-domain`：`83 / 83 PASS`
    - `medslot-infrastructure`：`41 / 44 PASS`，3 项失败均为 WSL2 时钟回跳触发 `ClockUncertain`（`diffMicros=680029`、`173501` 与 `CLOCK_UNCERTAIN`）。
  - **说明**：按负责人指令暂不排障 WSL2 时钟且绝不放宽时钟守卫；两轮原始失败日志均完整保留，不跨轮拼接宣称单次退出码 0。

## 5. 分阶段耗时与未完成项

- **耗时**：阅读分析与 §2 整改编码约 10 分钟；BitSet 核心算法与单测约 8 分钟；`BitSetIndexAndRemediationIT` 联调与 SQL 列名修正约 10 分钟；R2 跨午夜缺陷修复与性能实验约 5 分钟；两轮 19 类宽回归约 10 分钟；文档收尾约 3 分钟。
- **NOT RUN / 非本批范围**：Redis Bitmap、跨请求全局缓存、全局 SingleFlight、生产预约写 HTTP 入口、CP-SAT、取消与原子改约、完整事故恢复、RabbitMQ 新增消费、前端开发、模块 3 完整教学文档（交 B 整合）。

---

## 修订 r2：审查整改与 BitSet 热路径优化（2026-12-15）

- **r2.1 整改落地**：
  1. **设备能力二分图增广匹配**：`InternalFulfillmentService.verifyCurrentSafetyRelationsAndQuotaDay` 改为单条 `ANY(?::uuid[])` 批量读取 `equipment_capability`，按 `quantity` 展开能力槽并运行二分图增广路径匹配（`augmentEquipmentMatch`），杜绝同一设备被重复计入多个能力需求。
  2. **BitSet 热路径校验和优化与内存估算**：`BitSetTimeGrid.intersectAndRecover` 新增 `verifyEachMask` 参数，`BitSetAvailabilityEvaluator` 在缓存构建信任边界校验一次 `DualStartMask.verifyIntegrity()`，热循环 `AND` 不再重复全量哈希；内存估算补齐精确区间数组及键/对象开销（`bytesPerMask + 48L * exactRanges.size() + 256L`）。
- **验证结果（2026-12-15）**：
  - `medslot-domain` 全量单测：`86 / 86 PASS`（含 `BitSetTimeGridTest` 4/4 与 `UnitDayPlanCodecTest` 3/3）。
  - `BitSetIndexAndRemediationIT`：`3 / 3 PASS`；`DatabaseMigrationIT`：`13 / 13 PASS`（含 V42 升级）。
  - WSL2 时钟回跳按负责人要求暂不专项排查，保留已有守卫。
