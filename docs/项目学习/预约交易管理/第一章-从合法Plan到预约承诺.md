# 第一章：从合法Plan到预约承诺

核对日期：2026-12-17。模块4「预约交易管理」，F06-01～04、11～13的生命周期与交易交接，核心C1。本轮只修改教学，后端/数据库/原生/性能测试均NOT RUN，引用原验证不算重新验收。后续章节深入防超卖、锁序、原子预占、确认幂等、到期回收及取消改约。

承接[模块3整合篇](../资源检索与组合调度/整合篇-从患者预约请求到合法Plan.md)。本章内嵌必要业务与数据摘要，可以独立解释“方案、临时承诺、正式预约”差别，不需要打开源码或接口网页才能理解；算法推导不再重复。

## 1. 患者看到有时间，为什么还要点预占和确认

患者P在T机构有订单O修订3，包含检查A、B。A服务20分钟，B服务15分钟，A结束至少10分钟后才能开始B。两项都使用设备E、人员S，分别使用房间R1、R2；设备各提前5分钟准备、结束后再保护5分钟，A房间另有10分钟后占用。耗材C分别需2份和1份，设备普通日配额合计需2次。

沿用模块3的合成日期与Asia/Shanghai时区，不代表临床规则或本轮实际请求。一份备选是A在09:10～09:30、B在09:40～09:55；设备占用分别为`[09:05,09:35)`、`[09:35,10:00)`，相接合法。患者已有09:55～10:15的其他安排，新服务恰在09:55结束，没有重叠。

模块3已经根据某个一致快照算出这份安排，但在P阅读期间，Q可能先占了设备，管理员可能发布新规则，P的会话也可能被撤销。求解成功只能证明当时输入下可行，不能替P锁住未来。三个业务动作因此分开：

1. 生成并展示Plan：供比较，不为每份备选占资源。
2. P明确选择一份，建立Hold：在权威事务内重验并临时预留全部必要资源与数量。
3. P确认有效Hold：转换为正式Appointment和ExamTask，保留同一承诺，不重新抢一套资源。

这样可以给患者一个短暂确认窗口，又避免仅仅浏览多份方案就长期占满设备。超时回收是正式业务事务，不靠浏览器关闭、Redis TTL或MQ自身判断。

## 2. 四个对象为什么不能合成一个“预约状态”

|对象|回答什么|持久化及身份|不能误解成什么|
|---|---|---|---|
|Plan|哪份完整安排供本人选择|schedule_plan的tenant/id、group/rank、摘要和不可变内容|不等于资源已经保留|
|Hold|哪份安排已被临时原子承诺|booking_hold及hold_item、allocation和预留账|不等于已经产生正式Appointment|
|Appointment|本人确认的这次组合预约|appointment，关联一个Hold和订单修订|不等于所有检查均已完成|
|ExamTask|组合预约里某一项检查的实际执行对象|exam_task，关联appointment/hold/item|不等于检查项目目录或订单条目本身|

订单条目表示必须完成什么；ExamTask表示这次正式预约中的具体执行任务。相同项目的两个条目也不能被合并成一个任务。人员档案、资源unit和患者账号同样不是这些对象的替代标识。

同一次生成可以展示最多K份Plan，当前K为1～5；它们可能相互竞争同一个设备时段，不能各建一份Hold。一个Hold包含A、B全部条目，预约原子性不是逐项发送两个独立成功请求。确认后Appointment关联这一个Hold，再为A、B建立各自ExamTask。

当前默认配置在`SchedulePlanService`中：Plan TTL 300秒、Hold TTL 120秒、患者活动Hold上限2。它们是实际配置基线，不是所有协议永久不可变的医学规则；当前限额还合计活动改约offer等相关预留，不能简单只数booking_hold两行。

## 3. 真实数据库怎样表达关系和不变量

当前依据V40～49读取，以下只列本章必需字段，不把历史初始DDL当最终全表定义：

|表|真实关键字段和类型|业务保护|
|---|---|---|
|schedule_plan|tenant_id/id/owner_principal_id/patient_id/order_id/group_id uuid；order_revision bigint；rank int；plan_digest/snapshot_digest/domain_id varchar(64)；canonical_plan/constraints jsonb；state varchar(16)；expires_at timestamptz|复合主键tenant/id，tenant/group/rank唯一；内容不可变；绑定本人、订单修订与期限|
|booking_hold|id/principal_id/patient_id/order_id/plan_id uuid；order_revision/version bigint；canonical_plan jsonb；created_at/expires_at/confirmed_at/released_at timestamptz；state varchar(16)|tenant/plan_id唯一，防同Plan重复建立不同承诺；保留规范内容与版本|
|hold_item|hold_id/item_id/patient_id uuid；patient_span tstzrange|记录订单各项与含患者偏移的计划占用|
|resource_allocation|hold_id/item_id/parent_id/unit_id uuid；resource_kind；span tstzrange；active boolean|具体容量unit与实际需要的计划区间，不只是设备类型|
|stock_reservation/quota_reservation|hold_id/item_id及consumable_id或bucket_id uuid；quantity bigint；released_at/consumed_at timestamptz|明确哪份需求预留、释放或实耗，不能只改余额不留明细|
|appointment|id/hold_id/patient_id/order_id uuid；order_revision/version bigint；status varchar(24)；confirmed_at timestamptz|tenant/hold_id唯一，一份Hold不能确认成多份预约|
|exam_task|id/appointment_id/hold_id/item_id uuid；状态及服务时间|逐项履约与医疗事实保护，后续不得任意删除或移动|
|operation_receipt|tenant_id/principal_id、operation_type/idempotency_key、request_digest、result_payload jsonb|绑定操作身份与请求，响应丢失时找回已提交结果|

V43的真实外键节选：

```sql
FOREIGN KEY (tenant_id, selected_hold_id, id) REFERENCES booking_hold(tenant_id, id, plan_id)
```

三个位置依次对应租户、选中Hold、当前Plan。它不仅要求“存在某个Hold”，还要求该Hold的plan_id就是当前Plan，拒绝把别人的或另一方案的承诺挂到这里。selected_hold_id为空时不强制已有关联，才能保存尚未选择的Plan。

同一迁移还有真实约束：

```sql
CHECK ((state = 'SELECTED') = (selected_hold_id IS NOT NULL))
```

内容不可变触发器只允许VERIFIED转SELECTED或SUPERSEDED，且不能改时间、规则、摘要等内容列。`VERIFIED`是验证状态，是否仍可选择还取决于expires_at、本人身份及当前事实；没有用一个EXPIRED状态自动替代这些判断。

后续V46增加purpose=BOOKING或WAITLIST，以及Hold的REVOKED等关联能力；V47增加booking_span_guard，通过源表触发器为普通患者/资源占用建立镜像，与候补差量统一排斥。V48/49加入履约及事故约束。因此后面讲防超卖时，必须讲当前guard，不能只复制V40独立resource_allocation排斥。

## 4. Plan ID、三个摘要和请求摘要各管什么

Plan ID负责定位；planDigest绑定具体不可变安排。即使ID碰巧存在，内容被改动也不能继续提交。snapshotDigest绑定事实和版本，domainId绑定有限候选域；患者条件还有constraintDigest。摘要不能替代权限，也不能证明没读取的事实已经完整。

正式本人Hold入口接收服务端Plan ID与摘要、业务幂等键，不让浏览器重新上传服务时长、设备、unit、余额或患者ID来定义预约。`SchedulePlanService.loadPersistedPlan`真实读取SQL，核对日期2026-12-17：

```sql
SELECT canonical_plan::text FROM schedule_plan WHERE tenant_id = ? AND id = ? AND purpose = 'BOOKING'
```

该方法把规范内容解析成TrustedCandidatePlan，之后仍须检查状态、本人、摘要与期限；方法名里的Trusted不是“永不再验证”。BOOKING用途隔离防止普通预约工具消费候补专用Plan。数据库持久化让重启后仍能恢复，不依赖某个JVM里还留着搜索结果。

`CanonicalHoldPlan.canonicalJson`真实节选，文件在`backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/booking/CanonicalHoldPlan.java`：

```java
var root = new LinkedHashMap<String, Object>();
root.put("version", plan.v3Binding() != null ? "v3" : "v2");
```

后续按固定字段、规范排序和微秒精度编码真实安排，再计算SHA-256；不能对任意JSON空白、数据库jsonb打印顺序或Object.toString直接求hash。当前正式持久Plan为v3，旧v1/v2兼容分支不代表浏览器可以绕过当前v3边界。

另一个requestDigest绑定“哪个主体以什么操作选择哪份方案”等操作输入，用于识别同键异载荷。planDigest不是幂等键；相同方案的两个不同操作也不能只因摘要相同混成一个回执。回执在事务内提交，重放先核对绑定，再返回原结果；具体幂等顺序在第四章展开。

## 5. 一条请求链，三段不同的事务职责

```text
PATIENT本人 → PatientBookingController
  生成：SchedulePlanService.generatePlans
    → 必要的旧预占惰性回收 → 本人RR快照
    → 结束读事务 → 求解与两层验证
    → 本人短写事务重验订单/规则 → 登记Plan组
  选择：SchedulePlanService.createHold
    → 必要惰性回收 → InternalBookingHoldService
    → 本人根写事务：核对Plan/版本/安全/占用/数量
    → 一起写Hold、全部占用/预留、回执、事件、Timer、Plan消费
  确认：InternalAppointmentConfirmService
    → 本人根写事务：锁后重验状态/期限/版本/授权及自身占用
    → Hold转CONFIRMED，建立Appointment和ExamTask，写确认回执/事件
```

身份由认证Actor及事务内会话核验决定，tenant路径参数也必须匹配。读取事务释放后才求解；提交事务不运行求解器、不等待MQ网络或用户点击。Plan登记会写数据库，生成入口也可能先回收已过期旧Hold，不能笼统说“查方案绝无写入”；准确说法是新候选未被选择前不新增它自己的资源预留。

`InternalBookingHoldService`在Plan行锁内核对归属和状态。以下是真实相邻分支节选：

```java
if ("SELECTED".equals(st)) {
    throw new HoldException(ErrorCode.CONFLICT, "schedule_plan already selected");
}
if ("SUPERSEDED".equals(st)) {
    throw new HoldException(ErrorCode.STALE, "schedule_plan superseded by newer group");
}
```

同键同请求已有回执时会先走回放，不是每次重试都因SELECTED失败；换键重新创建则不能借同一Plan获得第二个Hold。消费Plan的真实条件写为：

```sql
UPDATE schedule_plan
SET state = 'SELECTED', selected_hold_id = ?
WHERE tenant_id = ? AND id = ? AND owner_principal_id = ? AND plan_digest = ? AND state = 'VERIFIED'
```

它与资源、数量、回执、Timer同事务；更新行数必须为1，否则抛冲突并回滚。不能先独立标已选择再逐个写资源，也不能资源写成功后把Plan消费失败忽略。

## 6. 用同一案例观察数据怎样变化

选择模块3第二名：A09:05～09:25，B09:40～09:55。设备占用A`[09:00,09:30)`、B`[09:35,10:00)`；不是界面默认替患者选第一名。这里假设耗材初始定义3份、原reserved=0/consumed=0，普通设备桶容量2、原held=0/used=0，其余必要桶也足够。

|时点|对象及状态|资源和数量结果|
|---|---|---|
|生成成功|组G有若干Plan，均VERIFIED，selected_hold_id=NULL|没有为这些备选新建allocation；库存reserved仍0，配额held仍0|
|本人选择并预占成功|所选P2变SELECTED→H；H=HELD、version=1；hold_item有A/B|两项全部具体unit/患者占用生效；耗材预留2+1=3，普通设备配额预留2；guard同步保护|
|在期限内确认成功|H=CONFIRMED，确认推进版本；Appointment=CONFIRMED；两ExamTask=SCHEDULED|不重新抢或重复预留同一套资源；确认不是开始检查，耗材不在此刻自动转实耗|
|确认后进入现场|ExamTask逐项推进履约状态|真实usage、清理保护、库存实耗属于模块6，不因Appointment已确认就视为已执行|

未选同组Plan不会同时产生第二套占用；再次提交仍须检查订单当前承诺，不能仅看其他Plan还标VERIFIED。新成功生成普通组会原子使旧VERIFIED组SUPERSEDED；无候选或登记失败不应先销毁旧组。

过期是另一个分支：H还处于HELD且到期，由回收事务将其置EXPIRED，释放活动计划占用和未消耗预留，推进相应版本/事件。P2保持历史SELECTED，并不重置为VERIFIED供无限重复使用。已确认的H不能再被迟到过期消息释放。REVOKED等候补关联状态另有授权流程，不把它当普通用户任意撤销接口。

## 7. 两个期限和三个版本，不能混着使用

Plan TTL从快照asOf加300秒，登记时不重新续期。假设教学asOf当地14:00，Plan截止14:05；14:04才选中，Hold不能自动获得到14:06的两分钟。

当前实际计算还取Plan期限、默认Hold TTL、最早占用起点等上界。真实节选：

```java
Instant ttlEnd = now.plus(policy.ttl());
Instant expiresAt = ttlEnd.isBefore(plan.planExpiresAt()) ? ttlEnd : plan.planExpiresAt();
```

后面还会按显式内部期限及最早占用进一步缩短，并拒绝不合法时窗。因此示例14:04选择、最早占用在次日时，Hold最多到14:05；最早准备时间若更早，则还会进一步受限。所有now来自权威事务锁后的数据库时间，不以客户端发送时刻延长。

expectedRevision是任务单修订，expectedHoldVersion是预占版本，appointment.version是正式预约聚合版本；它们分别约束不同对象，不能传一个数字“3”代替所有版本。Plan还绑定资源/日/数量/实际主体等期望版本。预占自己会改变资源版本，确认需识别自身承诺并重验，不能机械要求所有资源仍等于查询前版本；第四章深入该逻辑。

## 8. 代表性失败：哪些东西必须保持不变

|情形|实际保护|失败后应观察什么|
|---|---|---|
|另一患者拿到P2 ID及摘要|本人principal/patient、租户与订单归属重验|不给他建立H，不泄露P的详细安排|
|客户端改了设备/时间|只能引用已登记内容，规范摘要与行摘要校验|不接受“同ID新内容”|
|新组已替代P2|SUPERSEDED分支拒绝|不复活旧Plan，不抢资源|
|Q先占了设备，P稍后选择|锁内版本、当前冲突、安全与数量重验|P整笔失败，不能残留房间或少扣/多扣耗材；Q承诺保持|
|写完部分资源后故障|同根事务回滚|本次H/条目/占用/预留/回执/事件/Timer与Plan消费不留半套|
|已提交但HTTP响应丢失|凭原操作身份查回执或同键重试|查回同一H，数量不再增加；不能直接换键再抢|
|服务重启|从数据库加载Plan、Hold和回执|不靠JVM内存猜此前是否成功；重启不重置期限|

幂等回执记录的是已提交操作结果；查询当前Hold又可能看到它后来EXPIRED或CONFIRMED，不能把历史“创建成功”理解为资源现在仍被临时占用。业务结果与当前状态需要同时解释。

## 9. 已有证据、定位与下一章

`PatientBooking01AIT.fullHttp01ALifecycleSecuritySupersessionRestartReplayContentionRollbackAndExpiry`覆盖本人生命周期、越权、组替代、持久化恢复/回放、竞争、回滚及过期；`constraintDigestCanonicalDeterminism`检查规范编码稳定性。01B补正式确认、跨进程恢复和确认/过期竞争。原记录见[本人预约验证](../../验证记录/D-M04-01-患者本人预约与承诺结果恢复.md)，不能将01A早期OpenAPI“四接口”描述当当前接口总数。

本轮只静态核对当前源码、V40/41/43/46/47及关联边界，没有运行上述测试，不新增PASS数量、性能数据或外部Chat试讲结论。ADR002本人预约/变更限定段已获采纳，整份仍有PROPOSED内容；不因教材存在批准全部方案。接口联调采用实际springdoc/OpenAPI，不新建字段手册。

主要源码均在`backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/booking/`：SchedulePlanService、CanonicalHoldPlan、InternalBookingHoldService、InternalAppointmentConfirmService和HoldExpiryService；HTTP入口在server/booking/PatientBookingController。正文节选核对日期均为2026-12-17。学习时可先回答：为什么哈希不是授权，为什么确认不再预留一次，为什么SELECTED不表示仍有临时有效Hold，为什么查询与提交不能共用一个长事务。

本章按教学规范8.4～8.6进行离线内容自查，模块4仅第一章完成，完整模块交付尚未关闭。下一B-M04-T02「多资源预约为什么不会超卖」，深入当前根事务锁、半开区间、unit、V47统一guard与库存配额防线，配真实竞争/失败终态；可以立即开始，无需等待其他Agent。

下一篇：[第二章：多资源预约为什么不会超卖](第二章-多资源预约为什么不会超卖.md)。

整套业务入口：[整合篇：从患者选择方案到预约、取消与改约](整合篇-从患者选择方案到预约取消与改约.md)。
