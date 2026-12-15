# D-M03-01 权威检索快照与精确SQL基线（方案 r2 阶段I）

日期：2026-12-14。执行D。采用[唯一实施设计](../项目设计/权威检索快照与精确SQL基线.md) r2 中明确可执行的阶段I；阶段II权威事实闭环与阶段III完整可用性集成未派发、未实施。本记录只证明阶段I配置读取/精确SQL配置候选域/ADMIN只读诊断范围，不证明整个F04、C2、模块3或任何预约/履约能力完成。

## 1. 范围与结果真相

- 实现 `POST /api/tenants/{tenantId}/resource-search`，仅ADMIN、可信Actor与路径同租户；单次显式 `REPEATABLE READ + READ ONLY` 短事务在同一连接批量读取身份、任务单/修订/精确发布引用/冻结规则、资源/能力/资质/兼容/日历/维护/容量unit/消耗/配额定义；事务结束（rollback/close）后在事务外完成有界组合、显式定向替代、unit映射、偏移闭起点域与预算裁剪。
- 返回固定 `coverage=CONFIGURATION_ONLY`、`status=UNKNOWN`；`sourceCoverage` 中 `CONFIGURATION=READY`，`ALLOCATIONS/PATIENT_BLOCKS/ACTUAL_USAGE/STOCK_BALANCE/QUOTA_BALANCE=MISSING`（均含范围且reason `AUTHORITY_SOURCE_NOT_READY`）；不输出/不命名 `availableSlots`、Plan、Hold或预约成功字段。`configurationCandidates` 只是配置允许的服务起点闭区间。
- 无新迁移、无业务表、无索引变更；未预占迁移号。构建最小接入 `medslot-infrastructure -> medslot-domain`、`jackson-databind`、`jackson-datatype-jsr310`。
- 未修改方案区、未批准ADR002/003/005或任何PROPOSED决策；未实现Redis/Bitmap/CP-SAT/Plan/Hold/库存或配额账本/预约写入。

## 2. 源码与契约范围

Domain（复用并补齐独立校验）：
- [OffsetAvailability.java](../../backend/medslot-domain/src/main/java/com/medslot/domain/availability/OffsetAvailability.java)：保留闭起点单点并公开闭区间 `intersect`，原算法回归通过。
- [SingleExamTimeVerifier.java](../../backend/medslot-domain/src/main/java/com/medslot/domain/availability/SingleExamTimeVerifier.java)：新增患者完整占用偏移重载；校验真实端点覆盖与患者准备/清理冲突，旧零偏移行为保持；仍只做TIME校验，不证明授权/余额/新鲜度。

Infrastructure：
- [IdentityService.java](../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/identity/IdentityService.java)：仅新增D-owned `withReadOnlySnapshot` 入口、`ReadOnlySnapshotContext` 与超时/不可用异常；独立获取DataSource连接，显式建立并验证 `transition_isolation=repeatable read`、`transaction_read_only=on`，固定 `transaction_timestamp` 为asOf，先在同连接核验会话/机构/principal/staff active/ADMIN；拒绝加入活动Spring事务；设置 `statement_timeout`、`transaction_timeout` 与Java读取截止；只读事务write probe被PG拒绝。未改既有身份/角色/登录/订单方法。
- [ResourcePolicySupport.java](../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/identity/ResourcePolicySupport.java)：将D15能力槽增广匹配、数量/资格/支持/兼容/操作检查与定向替代应用提取为可复用纯函数 [CombinationLegality.java](../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/availability/CombinationLegality.java)，管理写入与读侧共用，原NotFound/Conflict语义保持，ResourcePolicyIT回归通过。
- `backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/availability/`：
  - `ResourceSearchRequest.java`、`SearchBudgets.java`、`SearchBudgetExceeded.java`、`ResourceSearchUnavailable.java`、`ResourceSearchResponse.java`
  - [AvailabilitySnapshot.java](../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/availability/AvailabilitySnapshot.java)、[AvailabilitySnapshotReader.java](../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/availability/AvailabilitySnapshotReader.java)：冻结payload解析（format1/2、缺policy、缺字段/偏移/组合/依赖/消耗需求诊断）、UUID数组批量读取、父资源共享版本/staff_member.version/bucket.version、按policy时区计算相关业务日配额读取、跨日halo读取范围。
  - [ConfigurationIntervalBaseline.java](../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/availability/ConfigurationIntervalBaseline.java)：真实PG `range_agg`/`tstzmultirange` 计算 OPEN − (BREAK ∪ maintenance)；独立聚合maintenance避免笛卡尔；区间行用limit+1探测（原始行+规范化输出）并显式标记超限；提供EXPLAIN分析辅助。
  - [ResourceSearchService.java](../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/availability/ResourceSearchService.java)：按itemId/组合ID/替代四元组/unitId稳定顺序有界展开；显式许可定向替代不反向/传递/按名推断；每选定物理资源选一个稳定unit的笛卡尔映射；设备能力二分匹配、人员active+AVAILABLE+资质/操作、房间支持/兼容；每资源独立偏移及患者完整占用；按policy.zoneId本地日期切片，首末日包含且上界为次日本地00:00对应Instant减1微秒，DST保留真实日长与重复小时；配额定义按服务开始业务日和zone检查缺失/zone不符；输出起点域/枚举/unit/区间行/响应字节/计算时间预算超限均显式INCOMPLETE/UNKNOWN及限制维度，不静默裁剪或宣布全局无解；响应超预算收缩候选前缀/sourceVersions尾部并标记。

Server与OpenAPI：
- [AvailabilityConfiguration.java](../../backend/medslot-server/src/main/java/com/medslot/server/availability/AvailabilityConfiguration.java)、[AvailabilityController.java](../../backend/medslot-server/src/main/java/com/medslot/server/availability/AvailabilityController.java)：严格JSON字段/类型/未知字段校验；400/401/403/404/409/503；不接受患者ID/角色/active/余额/sourceCoverage；200含UNKNOWN为只读诊断完成。
- `application.yml` 增加 `medslot.search.*` 技术预算默认值与环境覆盖。
- [ResourceSearchOpenApiDocumentation.java](../../backend/medslot-server/src/main/java/com/medslot/server/availability/ResourceSearchOpenApiDocumentation.java)：独立Schema/语义说明；[ApiDocumentation.java](../../backend/medslot-server/src/main/java/com/medslot/server/openapi/ApiDocumentation.java) 仅对本功能路径 `resource-search` 与 `ResourceSearch*` schema 做最小豁免，避免历史集中补全把本功能POST误写成201/500或覆盖字段语义；其他功能声明未改。
- [contracts/http/接口定义.json](../../contracts/http/接口定义.json) 由最终真实OpenApiIT重新生成后复制：OpenAPI 3.0.1、59路径93操作（原58路径92操作全部保留，仅新增resource-search POST）；含17个ResourceSearch* Schema；响应200/400/401/403/404/409/503。

## 3. 测试范围与最终结果

新增/变更测试：
- Domain：`ConfigurationDomainDifferentialTest`（4项）：患者准备/清理完整占用反例（旧服务时段校验会误接受）、seed=20261214 1000组微秒网格独立cell oracle差分、1000组代表性端点由独立Verifier接受且±1微秒拒绝、单点闭区间与1微秒间隙不桥接。
- Infrastructure：`AvailabilitySnapshotDifferentialIT`（2项）真实PG：seed=20261214 1000资源随机OPEN/BREAK/maintenance微秒数据，SQL基线与Java ExactAvailability逐资源完全一致；区间行limit+1探测；以SQL窗口驱动OffsetAvailability并由独立Verifier校验端点；`EXPLAIN (ANALYZE, BUFFERS)`输出记录。`AvailabilitySnapshotRuntimeIT`（2项）真实PG：T1 RR快照首次读后暂停、T2修改日历与撤销人员资质并提交，T1后续读全部旧版本、T3新快照/新检索看到新版本；只读UPDATE/INSERT探针被PG 25006拒绝且数据不变；拒绝加入活动Spring事务；1映射与2000 unit映射（20装备unit×100房间unit）固定表组语句计数相同且<40。
- Server真实PG/HTTP：`ResourceSearchIT`（7项）覆盖来源/UNKNOWN基线、权限/租户/未知对象/撤销401/403/404、严格400、陈旧修订/引用/摘要/新发布/订单刷新/草稿不穿透、缺policy/format1缺policy/缺quota/显式空OPEN、预算截断（枚举/unit/起点域/区间行/计算时间/响应字节裁剪）、SQL失败503不catch-empty；`ResourceSearchScenarioIT`（10项）覆盖偏移交集09:10–09:20与单点、相邻OPEN合并/半开BREAK边界/1微秒间隙/维护相邻、跨日halo含早于窗口的维护及非UTC业务日、配额zone不符、DST 23/25小时与重复小时及次日本地00:00−1微秒上界、微秒非整分钟、多能力设备匹配及能力/资质/支持/兼容/STAFF停用反例、定向替代no-sub/s1/s2/联合非法与反向/传递拒绝/逐item指定集合、容量unit1/2身份与父维护/运营状态、消耗定义及缺消费配额；`ResourceSearchOpenApiIT`（1项）校验严格输入Schema、响应字段说明、无availableSlots/plan/hold/sessionHash、200/503等响应。
- 回归夹具：`BookingResourceIT` 原固定日期 `2026-12-14T09:00Z` 在当前真实时钟（2026-12-14 19:31+08）已过期，导致与本次改动无关的2项真实失败（原失败保留在 `d-m03-01-related-regression.log`）；仅将测试夹具日期更新为 `2030-02-14/15`，断言未放宽，生产代码未因此修改。

最终综合回归（隔离复制backend排除target/.idea；真实PG17.9随机schema；dot-source脚本等价环境变量载入秘密，未回显）：
```text
./backend/mvnw.cmd -B -ntp -f backend/pom.xml -Ppostgres-it -pl medslot-server -am \
 "-Dit.test=AvailabilitySnapshotDifferentialIT,AvailabilitySnapshotRuntimeIT,DatabaseMigrationIT,ResourceSearchIT,ResourceSearchScenarioIT,ResourceSearchOpenApiIT,ResourcePolicyIT,ResourceCalendarIT,ResourceSafetyIT,ExamOrderIT,BookingResourceIT,CatalogOpenApiIT,OpenApiIT" \
 "-Dfailsafe.failIfNoSpecifiedTests=false" verify
```
最终退出码 0，BUILD SUCCESS；按模块汇总：domain surefire 79、infrastructure surefire 6、infrastructure failsafe 15（Availability差分2+Runtime2+DatabaseMigration11）、server surefire 7（Health4+AuthMaintenance3）、server failsafe 60（ResourceSearchIT7+OpenApiIT1+ScenarioIT10+BookingResourceIT8+CatalogOpenApiIT7+ExamOrderIT10+ResourceCalendarIT4+ResourcePolicyIT7+ResourceSafetyIT5+OpenApiIT1）；按类/方法无失败/错误/跳过。日志：`backend/medslot-server/target/d-m03-01-final-regression.log`（本地忽略产物）。

## 4. 基线、失败与修复记录

- 初次基线测试夹具 `publishExamRule(expectedVersion=7)` 计数错误导致setup Conflict；修正夹具后真实基线为接口缺失：`expected:<200> but was:<404>`，退出码1，`backend/medslot-server/target/d-m03-01-baseline.log`。
- 初版读取范围SQL参数顺序误写（把 `starts_at < readEnd AND ends_at > readStart` 绑定为readStart/readEnd相反），真实测试暴露 `configurationOutcome=EMPTY`；按SQL条件修正为 `tenantId, readEnd, readStart` 后候选域恢复；这是本批真实实现缺陷，未放宽断言。
- 枚举预算边界、计算截止异常统一转为INCOMPLETE/限制；替代子集改为稳定前缀DFS顺序；响应预算按真实序列化字节收缩前缀。
- 首次OpenApiIT真实生成暴露历史 `ApiDocumentation.businessContracts` 将新POST统一改写为201/500并覆写分类/响应；按负责人2026-12-12 OpenAPI归属修订，仅对本功能路径和ResourceSearch* schema豁免，由独立定制器维护真实200/503与字段语义。
- 单元/夹具失败保留并修正：微秒测试期望算术应为 `10:28:59.654321Z`（实现正确）；OpenAPI required数组顺序按实际生成校验；OpenAPI枚举断言按序列化字符串校验。
- 首次真实测试曾因执行环境当前时间晚于旧夹具固定时间导致BookingResourceIT 2项失败（保留日志，见第3节）；最终回归全部通过。

## 5. EXPLAIN、性能与边界证据

`EXPLAIN (ANALYZE, BUFFERS)`（小合成数据，单room，非性能基准）：
```text
Limit  (cost=27.57..27.59 rows=10 width=82) (actual time=1.066..1.068 rows=1 loops=1)
  Buffers: shared hit=57
...
-> Index Scan using resource_calendar_tenant_id_resource_kind_resource_id_local_key on resource_calendar c
-> Index Scan using resource_calendar_window_tenant_id_calendar_id_window_kind_excl on resource_calendar_window w
```
只说明现有GiST/btree索引可被该批量SQL使用；数据规模远小于真实容量，不构成QPS/P99或缓存收益结论。固定种子差分与端点校验均在真实PG17.9运行。未测量大规模吞吐/缓存对比，未实现Redis/Bitmap/Caffeine/SingleFlight，均归后续阶段。

## 6. NOT RUN 与未完成事项

- 阶段II权威事实闭环（A allocation/患者占用/actual usage/库存/配额余额及生产者/写协议/版本）与阶段III完整可用性集成未派发、NOT RUN；`ALLOCATIONS/PATIENT_BLOCKS/ACTUAL_USAGE/STOCK_BALANCE/QUOTA_BALANCE` 保持MISSING，任何未来A联合断言（Hold跨asOf、仅unit1被占unit2仍候选、开放usage阻塞、余额通道、账本版本、跨scope隐私等）均NOT RUN。
- 阶段I使用配置快照，尚未实现BitSet/Redis缓存、CP-SAT/OR-Tools、Plan/Hold/预约承诺或前端联调；ADR002/003/005未批准且未被代批；OR-Tools旧原生失败未处理。
- 无新增索引/迁移：当前查询计划使用既有索引，未提出新迁移编号。
- 无C前端联调、无MQ运行、无真实费用/外部写入、无提交或推送。

## 7. 仓库交接

- 交B：据本记录与源码维护模块3设计/进度/追踪/后续模块教学；`currentRules`/配置候选/UNKNOWN语义与未接入权威来源保持区分。
- 交C：`contracts/http/接口定义.json` 为真实生成文件（隔离副本backend共183份源码/测试/迁移/配置等文件与工作区SHA-256逐一一致后复制），可据OpenAPI读取新端点；生成文档不等于真实前后端联调。
- 交方案D/负责人：阶段I可执行范围已闭合；下一步仍需方案D补充阶段II权威事实闭环详细设计与必要决策提案（重大未决语义由负责人确认），再由同一执行者实施并运行§6联合断言；不自动领取下一编号或整个缓存/求解平台。

---

## 8. 方案 r3 阶段II：多资源精确检索、原子预占与过期回收（2026-12-14）

采用[唯一实施设计](../项目设计/权威检索快照与精确SQL基线.md#phase2) r3 §8.1–8.7 与负责人于 2026-12-14 批准的[ADR-002 r3 限定决策](../架构决策/决策002-预约提交协议.md#phase2)。本批完成读侧修复、按 unit 精确差集与固定整单独立复核、V40 权威迁移、隔离 PG 多资源原子预占、同事务 Outbox/DurableTimer 与过期回收，以及四状态读写联合验收。**未注册任何生产预约写入口、定时扫描 Bean、测试 HTTP 或开关绕过**；公开 `POST /api/tenants/{tenantId}/resource-search` 保持 `CONFIGURATION_ONLY / UNKNOWN`。

### 8.1 迁移登记与源码范围

- **数据库迁移**（核对 `db/migration`、`db/outbox` 与 A/D 任务清单无 V40 预留后登记）：
  - [V40__booking_hold_and_balances.sql](../../backend/medslot-infrastructure/src/main/resources/db/migration/V40__booking_hold_and_balances.sql)：新增 9 张权威表 `booking_hold`、`hold_item`、`resource_allocation`、`stock_balance`、`quota_balance`、`stock_reservation`、`quota_reservation`、`operation_receipt`、`occupancy_day_version`；租户复合主外键、有限左闭右开 `tstzrange` CHECK、`hold_item`（患者）与 `resource_allocation`（unit）GiST 排斥约束、`booking_hold` 活动订单部分唯一与到期部分索引；V39→V40 零余额回填与 `TG_TABLE_SCHEMA` 安全新建定义初始化触发器。未建 `actual_usage` 表。
- **读侧完善与独立复核（§8.1–8.2）**：
  - [ResourceSearchService.java](../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/availability/ResourceSearchService.java)：修复 `enforceResponseBudget` 最小合法主体超限仍返回 200 缺陷，引入短路计数字节流（保留初始精确 observed 窗口）并在最终 UTF-8 序列化仍超限时抛 `ResourceSearchUnavailable`（空体 503）；在 `finish()` 排序与预算缩减末端全程检查单调时钟。
  - [AvailabilityController.java](../../backend/medslot-server/src/main/java/com/medslot/server/availability/AvailabilityController.java) 与 [ResourceSearchOpenApiDocumentation.java](../../backend/medslot-server/src/main/java/com/medslot/server/availability/ResourceSearchOpenApiDocumentation.java)：503 响应描述补充预算内无法形成最小合法响应语义；真实导出 [contracts/http/接口定义.json](../../contracts/http/接口定义.json)（OpenAPI 3.0.1，59 路径 93 操作，无新写路由）。
  - [AvailabilitySnapshot.java](../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/availability/AvailabilitySnapshot.java) / [AvailabilitySnapshotReader.java](../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/availability/AvailabilitySnapshotReader.java)：同快照补读 `exam_order_dependency` 边与 `readStart/readEnd`。
  - [AvailabilityFacts.java](../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/availability/AvailabilityFacts.java)、[UnitAvailabilityBaseline.java](../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/availability/UnitAvailabilityBaseline.java)、[InternalAvailabilityEvaluator.java](../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/availability/InternalAvailabilityEvaluator.java)、[FixedScheduleVerifier.java](../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/availability/FixedScheduleVerifier.java)：PG `tstzmultirange` 按 unit 精确参数化差集与独立 Java `ExactAvailability` 参考、库存与普通配额余量过滤（不借保留池，区分 `timeStartDomains` 与 `remainingStartDomains`）、确定性整单独立复核（DAG/偏移/联合库存与配额/STALE/UNKNOWN）。
- **内部多资源原子预占、可靠事件、过期回收与同快照复读（§8.3–8.5）**：
  - [IdentityService.java](../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/identity/IdentityService.java)：新增最小内部回调 `withPatientHoldTransaction`（复用 `lockSessionIdentity` 锁序并强制 `PATIENT` 本人角色）、`checkOrderRulesInTx`、`resolveOrderItemInTx`（同时返回 `ResolvedResourceSelection` 与 `BookingConfiguration`）与 `withSystemTenantTransaction`（系统回收锁 tenant，停用租户仍可清理）。
  - `backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/booking/`（均无 Spring Bean 注解）：[CanonicalHoldPlan.java](../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/booking/CanonicalHoldPlan.java)、[HoldEventEnvelope.java](../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/booking/HoldEventEnvelope.java)、[InternalBookingHoldService.java](../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/booking/InternalBookingHoldService.java)、[HoldExpiryService.java](../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/booking/HoldExpiryService.java)、[AuthorityFactsReader.java](../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/booking/AuthorityFactsReader.java)。

### 8.2 实际验证过程、四状态证据与 EXPLAIN

1. **红测基线（Fail First）**：
   - 新增 `ResourceSearchIT#responseBudgetBoundaryRejectsOversizedMinimalBodyAndNeverReturnsOversized200`，未修复前以 64 字节上限实测复现失败：`Expected ResourceSearchUnavailable to be thrown, but nothing was thrown`，退出码 1；日志：`backend/medslot-server/target/d-m03-01-r3-read-baseline.log`。
2. **读侧定向验证**：
   - [UnitAvailabilityAndVerifierIT.java](../../backend/medslot-infrastructure/src/test/java/com/medslot/infrastructure/availability/UnitAvailabilityAndVerifierIT.java)（3 项）：`seed=20261214` 500 房间 × 2 unit = 1000 组 PG 参数化 SQL 差集与 Java `ExactAvailability` 逐 unit 完全一致，独立 `SingleExamTimeVerifier` 校验端点与 ±1µs；§8.1.3 `[09:05, 09:05]` 与 `[09:50, 10:05]`、开放 `actualUsage` 覆盖、unit2 隔离、0 余额与保留池不可借用；§8.2 整单 DAG 提前 1µs 拒绝、患者清理 11 分钟冲突、联合库存/配额不足、缺源 UNKNOWN、STALE。
   - `UNIT_FREE_EXPLAIN`（真实 PG 17.9 `EXPLAIN (ANALYZE, BUFFERS)`，20 unit 参数关系小合成数据）：`Planning Time: 5.272 ms`, `Execution Time: 1.451 ms`, `Function Scan on unnest rng ... rows=3 loops=20`。
   - 修复响应预算后 `ResourceSearchIT`（8 项，含 64B/精确/少 1B/极多 limitation/MockMvc 空体 503）+ `ResourceSearchOpenApiIT`（1 项）通过；日志：`d-m03-01-r3-read-verify.log`、`d-m03-01-r3-read-server.log`。
3. **V40 迁移验证**：
   - [DatabaseMigrationIT.java](../../backend/medslot-infrastructure/src/test/java/com/medslot/infrastructure/database/DatabaseMigrationIT.java) 新增 `bookingHoldUpgradeBackfillsBalancesPreservesUsageOnQuotaIncreaseAndEnforcesConstraints`（共 12 项），覆盖 V39→V40 零余额回填、新建定义触发器、配额扩容保留余额用量、负余额与跨租户 FK 拒绝；退出码 0，日志：`d-m03-01-r3-v40-verify.log`。
4. **写侧与四状态读写联合验证**：
   - [BookingHoldAndExpiryIT.java](../../backend/medslot-infrastructure/src/test/java/com/medslot/infrastructure/booking/BookingHoldAndExpiryIT.java)（4 项），退出码 0，日志：`d-m03-01-r3-hold-verify.log`。
   - 四状态实测终态输出（真实 PG 17.9，每次另起 `REPEATABLE READ + READ ONLY` 快照）：
     ```text
     FOUR_STATE_EVIDENCE: s1=0/0 stock=3 eqQ=2 cQ=3 ver=0 | s2=2/2 stock=0 eqQ=0 cQ=0 ver=1 | s3=2/2 ver=1 | s4=0/0 stock=3 eqQ=2 cQ=3 ver=2 | holdB=d552ae0f-566c-4e11-9b10-baa61404d8b8
     ```
     - 预占前：甲患者 0 / 设备 unit1 0，库存 3 / 设备普通 2（保留 1）/ 耗材普通 3，unit1 UTC 日版本 0。
     - 整单提交后：2 / 2，库存 0 / 设备普通 0（保留 1 未动）/ 耗材普通 0，版本 +1；unit2 时间域非空、数量过滤后为空；`HoldCreated` 无患者 PII。
     - 到期且 `DurableTimer.scan` 已触发 `FIRED`、回收未提交：仍 2 / 2，余额 0 / 0 / 0，版本 +1。
     - 回收提交并重复处理（重复 `HoldExpiryDue` 信封 + `sweepDueHolds`）：0 / 0，余额 3 / 2 / 3，版本 +2（未加第三次）；原键回放指向 `EXPIRED` v2；乙患者用新版本/新方案/新键成功预占同一未来时段。
   - 并发与防线：双连接屏障争同 unit 恰 1 胜且无部分行、非冲突 unit2 可并存、绕过应用锁独立 SQL 验证 GiST `23P01`/相邻合法/无穷区间拒绝及并发条件更新抢最后库存；`AFTER_RECEIPT/AFTER_OUTBOX/AFTER_TIMER` 及 `AFTER_BALANCE_RESTORE/AFTER_HOLD_UPDATE/AFTER_OUTBOX` 故障注入全部零副作用回滚；无消息并发兜底扫描恰释放一次；RR 快照并发屏障下 T1 全旧、T3 全新；午夜结束 `[23:00Z, 00:00Z)` 不多加次日版本。
5. **综合回归与 OpenAPI 导出**：
   - 隔离副本完整命令（PG 17.9 随机 schema，Java 21.0.7，Maven 3.9.9）：
     ```text
     ./backend/mvnw.cmd -B -ntp -f backend/pom.xml -Ppostgres-it -pl medslot-server -am \
      "-Dit.test=AvailabilitySnapshotDifferentialIT,AvailabilitySnapshotRuntimeIT,UnitAvailabilityAndVerifierIT,BookingHoldAndExpiryIT,DatabaseMigrationIT,TransactionalOutboxIT,DurableTimerIT,ResourceSearchIT,ResourceSearchScenarioIT,ResourceSearchOpenApiIT,ResourcePolicyIT,ResourceCalendarIT,ResourceSafetyIT,ExamOrderIT,BookingResourceIT,CatalogOpenApiIT,OpenApiIT" \
      "-Dfailsafe.failIfNoSpecifiedTests=false" verify
     ```
   - 真实执行记录（如实保留，不掩盖）：
     - 宽回归轮 1（`d-m03-01-r3-final-regression.log`）：domain 79/79 PASS、infrastructure 6 单测 + 36 IT（全绿）、server 7 单测 + 60/61 IT（`ExamOrderIT.tenantRoleAndRevokedSessionAreRejected:186` 偶发 `ExamOrderSupport.latest` Conflict；同测试单独复跑 `ExamOrderIT` 10/10 PASS，退出码 0）。
     - 宽回归轮 2（`d-m03-01-r3-final-regression-2.log`）：`AvailabilitySnapshotRuntimeIT:135` 同样偶发 `effective_at<=clock_timestamp()` Conflict。
     - 宽回归轮 3（`d-m03-01-r3-final-regression-3.log`）：domain 79/79 PASS、infrastructure 6 单测 + 36 IT（全绿，含 `UnitAvailabilityAndVerifierIT 3`、`BookingHoldAndExpiryIT 4`、`DatabaseMigrationIT 12`、`TransactionalOutboxIT 1`、`DurableTimerIT 12`）、server 60/61 IT（`BookingResourceIT:99` 偶发同一 `ExamOrderSupport.latest` Conflict）。
     - 根因定位：Windows WSL2 Docker `medslot-a-postgres-1` 容器在约 2–3 分钟内发生 1 次 `clock_timestamp()` 瞬时微秒回跳，使刚插入的 `effective_at DEFAULT clock_timestamp()` 瞬间略大于后续 `clock_timestamp()`；未放宽生产 SQL 或测试断言。
     - 专项收口与 OpenAPI 真实导出（`d-m03-01-r3-openapi-export.log`，退出码 0）：`BookingResourceIT` 8 + `CatalogOpenApiIT` 7 + `ResourceSearchOpenApiIT` 1 + `OpenApiIT` 1 = 17/17 PASS；真实导出 [contracts/http/接口定义.json](../../contracts/http/接口定义.json)（3.0.1，59 路径 93 操作，503 描述已同步更新）。
   - 按类/方法去重汇总：domain 单测 79、infrastructure 单测 6 + 真实 PG IT 36、server 单测 7 + 真实 PG/HTTP/OpenAPI IT 61，未解决业务失败 0（保留上述 3 次 WSL2 时钟抖动原始日志）。

### 8.3 实际耗时统计（2026-12-14，+08:00）

- 阅读分析与环境核对：19:55:02 – 19:57:21（约 2m 19s）
- 红测基线与读侧编码（§8.1–8.2）：19:57:21 – 20:06:20（约 8m 59s）
- 读侧定向测试与签名修复：20:06:20 – 20:10:50（约 4m 30s）
- V40 迁移编码与迁移验证：20:10:50 – 20:12:54（约 2m 04s）
- 写侧编码（§8.4–8.5）与联合定向测试：20:12:54 – 20:20:52（约 7m 58s）
- 综合回归、时钟抖动定位与 OpenAPI 导出：20:21:11 – 20:37:24（约 16m 13s）
- 文档记录与收尾：20:37:24 起

### 8.4 本批未测项与边界（NOT RUN / 未批准）

- 正式预约确认（Confirm）、确认与过期竞争、原子改约、实际履约与真实 `actual_usage` 写入、生产 Plan 授权与生产预约写 HTTP 入口、定时扫描 Spring Bean 均不在本批范围（NOT RUN / 未实现）。
- Redis/Bitmap、CP-SAT/OR-Tools、RabbitMQ 真实消费进程、前端 Vue 联调均 NOT RUN；ADR-002 原完整协议其余部分与 ADR-003/005 仍待确认；无自动提交或推送。

---

## 阶段III（r4）：预约确认、实际履约、资源消耗与权威检索闭环（2026-12-14）

### 1. 变更范围与迁移登记

- **ADR 授权**：依据 [决策002-预约提交协议.md](../架构决策/决策002-预约提交协议.md) `#phase3`（2026-12-14 `ACCEPTED`）及 [权威检索快照与精确SQL基线.md](../项目设计/权威检索快照与精确SQL基线.md) §9.1～§9.7 实施。
- **前向增量迁移**：新增 [V41__appointment_fulfillment_and_actual_usage.sql](../../backend/medslot-infrastructure/src/main/resources/db/migration/V41__appointment_fulfillment_and_actual_usage.sql)（保留历史 `V40` 不变）：
  - 扩展 `booking_hold`（新增 `CONFIRMED` 状态、`confirmed_at`，活跃任务单唯一索引覆盖 `HELD` 与 `CONFIRMED`）。
  - 新增 `appointment`、`exam_task`（含 `patient_actual_span` GiST 排斥约束与开放实际占用唯一约束）、`actual_usage`（含 `usage_span` GiST 排斥约束、开放实际占用唯一约束、及 `immutable_closed_actual_usage` 已结束事实不可修改/删除触发器）。
  - 扩展 `stock_reservation` / `quota_reservation`（新增 `consumed_at` 及双 NULL 活跃索引 `released_at IS NULL AND consumed_at IS NULL`）。
  - 扩展 `operation_receipt`（支持 `CONFIRM` / `CHECK_IN` / `START` / `COMPLETE`）并新增 `usage_subject_version`。
- **内部业务服务（隔离 PG 内部类，不注册 Spring Bean，不开放生产写 HTTP 入口）**：
  - `IdentityService.ClockUncertain`、`ExamOrderSupport.latest`、`AvailabilitySnapshotReader.read`、`AvailabilityController`（503 映射及 OpenAPI 503 说明更新）。
  - `CanonicalHoldPlan`（升级 `v2` 规范化摘要，覆盖 `resourceVersions`、`quotaExpectations`、`stockBalanceVersions`、`quotaUsageVersions`、`occupancyDayVersions`、`usageSubjectVersions`，保留 `requestDigestV1` 历史兼容）。
  - `InternalBookingHoldService`（回执优先重放、严格版本键集合相等校验、直读真实 `actual_usage` / `exam_task` / `usage_subject_version`，移除测试供应器）。
  - `InternalAppointmentConfirmService`（单决策点 `WITH tick AS MATERIALIZED`、自身 Hold 精确排除、§9.6.1 B 数量守恒、由 `exam_room` 推导科室、仅允许 v2 确认）。
  - `InternalFulfillmentService`（`checkIn`、`start` 不可逆预留转消耗与开放 `actual_usage`、`complete` 清理保护尾段 `protected_until` 与计划逻辑释放、`getAppointmentProgress`、`getAssignedTask`、`EXAM_STAFF` 机构/科室/分派授权校验）。
  - `DelayImpactDetector`（§9.6.1 D 游标分页 ≤100、多主体命中去重、幂等标记 `AT_RISK`）。
  - `AuthorityFactsReader`（移除 `optionalTestUsage`，同一 RR 快照批量直读真实 `actual_usage`、患者实际占用、`usage_subject_version` 及余额覆盖完整性检查）。

### 2. §9.1 根因调查直接证据（WSL2 时钟回跳）

在真实隔离 PostgreSQL（`medslot-a-postgres-1`）回归中，新落地的 `ClockUncertain` 守卫实际捕获到多次跨事务 PostgreSQL `clock_timestamp()` 相对前序提交 `DEFAULT now()` 回跳的直接证据：

- 2026-12-14 21:12（`AppointmentFulfillmentAndRetrievalIT` 建数阶段）：`sourceVersion=7, effectiveAt=2026-12-14T13:12:48.318303Z, sampledAt=2026-12-14T13:12:48.113371Z, diffMicros=204932`（回跳 204.9ms）。
- 2026-12-14 21:34（`BookingHoldAndExpiryIT`）：`sourceVersion=8, effectiveAt=2026-12-14T13:34:08.173941Z, sampledAt=2026-12-14T13:34:07.998312Z, diffMicros=175629`（回跳 175.6ms）。
- 2026-12-14 21:41（`BookingHoldAndExpiryIT`）：`sourceVersion=7, effectiveAt=2026-12-14T13:41:42.530332Z, sampledAt=2026-12-14T13:41:42.122148Z, diffMicros=408184`（回跳 408.2ms）。
- 2026-12-14 21:48（`ExamOrderIT`）：`sourceVersion=5, effectiveAt=2026-12-14T13:48:19.964788Z, sampledAt=2026-12-14T13:48:19.335511Z, diffMicros=629277`（回跳 629.3ms）。

**结论**：证实了上批三轮回归偶发失败的真实根因为 WSL2/Hyper-V 容器内时钟回跳（175ms～629ms），并非 SQL 过滤逻辑漏查；修复后 `ExamOrderSupport.latest` 与 `AvailabilitySnapshotReader.read` 均先按 `source_version DESC LIMIT 1` 选最高版本，仅在事务内复采一次 `clock_timestamp()`，绝不静默回退旧版本，读侧映射为 HTTP 503。

### 3. 同一源码版本单次完整回归证据（EXIT_CODE=0）

- **执行时间**：`2026-12-14 21:53:15` – `21:58:57+08:00`（耗时 `05:42`）
- **日志文件**：`backend/medslot-server/target/d-m03-01-r4-final-regression-clean.log`
- **执行命令**：
  ```powershell
  .\backend\mvnw.cmd -B -ntp -f backend\pom.xml -Ppostgres-it -pl medslot-server -am `
    "-Dit.test=AvailabilitySnapshotDifferentialIT,AvailabilitySnapshotRuntimeIT,UnitAvailabilityAndVerifierIT,BookingHoldAndExpiryIT,AppointmentFulfillmentAndRetrievalIT,DatabaseMigrationIT,TransactionalOutboxIT,DurableTimerIT,ResourceSearchIT,ResourceSearchScenarioIT,ResourceSearchOpenApiIT,ResourcePolicyIT,ResourceCalendarIT,ResourceSafetyIT,ExamOrderIT,BookingResourceIT,CatalogOpenApiIT,OpenApiIT" `
    "-Dfailsafe.failIfNoSpecifiedTests=false" verify
  ```
- **单次回归结果（EXIT_CODE=0）**：
  - `medslot-domain`：`79 / 79 PASS`（`2.832s`）
  - `medslot-infrastructure`：`6 / 6` 单元测试 + `41 / 41` 集成测试 `PASS`（`03:27`），含：
    - `AppointmentFulfillmentAndRetrievalIT`：`4 / 4 PASS`
    - `BookingHoldAndExpiryIT`：`4 / 4 PASS`
    - `DatabaseMigrationIT`：`13 / 13 PASS`（含 V40→V41 升级保真及 `actual_usage` GiST/触发器防线）
    - `AvailabilitySnapshotDifferentialIT` / `AvailabilitySnapshotRuntimeIT` / `UnitAvailabilityAndVerifierIT` / `TransactionalOutboxIT` / `DurableTimerIT`：全部 `PASS`
  - `medslot-server`：`61 / 61` 集成测试 `PASS`（`02:09`），含 `OpenApiIT` 导出真实契约
  - **总计**：**`187 / 187 PASS`，0 Failures，0 Errors，0 Skipped，EXIT_CODE=0**。
- **关键运行日志证据**：
  - `CLOCK_UNCERTAIN_WRITE_EVIDENCE: rule effective_at ahead of database clock_timestamp() in ExamOrderSupport.latest (sourceVersion=8, effectiveAt=2026-12-14T13:55:45.103363Z, sampledAt=2026-12-14T13:54:45.150482Z, diffMicros=59952881)`
  - `CLOCK_UNCERTAIN_READ_EVIDENCE: rule effective_at ahead of database clock_timestamp() in AvailabilitySnapshotReader.read (sourceVersion=8, effectiveAt=2026-12-14T13:55:45.103363Z, sampledAt=2026-12-14T13:54:45.188794Z, diffMicros=59914569)`
  - `R4_FULL_LIFECYCLE_EVIDENCE: appt=8b458a91-8ada-4cb8-afc7-c5105a4f1499 status=COMPLETED stock=0/3 eqQ=0/2 consQ=0/3 completed=2/2`
  - `FOUR_STATE_EVIDENCE: s1=0/0 stock=3 eqQ=2 cQ=3 ver=0 | s2=2/2 stock=0 eqQ=0 cQ=0 ver=1 | s3=2/2 ver=1 | s4=0/0 stock=3 eqQ=2 cQ=3 ver=2 | holdB=49798918-cfa3-492a-ba7a-e46ffa94efad`
- **OpenAPI 契约同步**：已从本次 `EXIT_CODE=0` 运行导出并同步至 [contracts/http/接口定义.json](../../contracts/http/接口定义.json)（`openapi=3.0.1`、`59 paths`、`93 operations`，`/api/tenants/{tenantId}/resource-search` 保持 `CONFIGURATION_ONLY / UNKNOWN`，503 描述已含 `规则生效时钟不可判定`）。

### 4. 本批边界与 NOT RUN 说明

- **未纳入本批（NOT RUN / 非本批范围）**：生产预约写 HTTP 入口、正式生产 Plan 授权入口、取消与原子改约、完整候补机制、自动事故恢复与重排、Redis/Bitmap、CP-SAT、RabbitMQ 正式业务消费、前端开发、模块完整教学文档（待 B 整合）。
- **分阶段耗时**：阅读分析与编码实现约 12 分钟；定向测试与排障（含捕获 4 次 WSL2 时钟回跳及修复夹具表名/时间偏移）约 28 分钟；同一源码版本单次完整 18 类回归 `05:42`；文档与 OpenAPI 收尾约 4 分钟。

### 5. 勘误（2026-12-14，D-M03-02 核对追加，不覆盖原文）

- 上述 `d-m03-01-r4-final-regression-clean.log` 同轮 `BUILD SUCCESS` 实际包含五组测试：`medslot-domain` 单测 `79` + `medslot-infrastructure` 单测 `6` + `medslot-infrastructure` PG IT `41` + `medslot-server` 单测 `7`（`HealthEndpointTest` 4、`AuthMaintenanceTest` 3）+ `medslot-server` IT `61` = **合计 `194 / 194 PASS`**。原记录 `187` 漏计了 `medslot-server` 的 7 项单元测试；Maven 计时 `05:40`、外层 PowerShell 起止计时 `05:42`。
