# 第六章：Agent改约取消与停止执行

患者已经有一份正式预约，现在说“把第二项改到明天下午”，或者“只取消第二项”。系统不能为了回答得快就把整张预约删掉重建，更不能把“算了，不用改了”解释成取消正式检查。

本章讲模块8的本人已有预约变更，覆盖F12-11～14、F13-06～10及必要F18，复用模块4的C1原子改约、C3候选求解和C4可靠执行。前章的新单双授权H/C只作必要复习：它们不能授权这里的改约或取消；本章用新的单动作G授权绑定真实变更预览。

事实依据为当前AgentPatientExecutionService、AgentChangeExecutionService、AgentChangeAuthStateMachine、PatientConstraintCodec、AppointmentChangeService/AppointmentChangeDiff，V45/56/58及04-r2/r3、05/06后续修正和INT-05证据。本轮仅写教材及静态核对，没有重新执行业务测试。正式入口仍要求identity profile、两个Agent开关和PATIENT本人原登录，默认关闭；HTTP字段查生成OpenAPI，不另建手写接口清单。

## 1. 先确认“改什么”，再讨论“怎样改”

使用**合成预约P**：有检查任务T1、T2、T3，T1已完成，T2/T3尚未开始。T2原来10:00～10:30使用甲设备，T3为固定后续检查。患者希望只改T2，其他项保持。

现实风险不是只有资源冲突：

- “第二项”指显示顺序还是某个真实taskId？文本与页面选择不一致怎么办？
- 原约曾要求甲设备、同日和最晚结束，患者没有重说是否就能丢掉？
- 患者只想停止当前对话，是否会误取消已有预约？
- 改约新方案失败，旧的资源是否还在？
- 变更已经提交但响应丢了，能否再做一遍？

因此当前链路把意图、范围、历史条件、预览、授权和提交分开。普通表单创建的预约也能进入这条链，不要求它最初由Agent预约。Agent只是受控入口，不能获得更宽的取消/改约权限。

## 2. 语言提议与真实目标集合怎样核对

### 2.1 不是出现“取消”两个字就执行

当前本地Python通过隔离提取器提交CHANGE_PROPOSAL_V1，Java再保守裁决。提议包含意图、极性、范围、任务别名、日期/时段、设备提及等；不含数据库凭证或可直接执行的SQL。

“取消会释放号源吗？”是查询，“不要取消”需澄清/保留原约，“停止这次对话”“不用改了”是STOP_RUN；改约与取消同时混用也会澄清。当前配置了Python但出现协议/EOF失败，不回退成一个可执行写方案，而返回EXTRACTOR_UNAVAILABLE_CLARIFY。

这是受限模板与Schema机制，不是通用中文理解能力。未支持表达安全澄清；正式服务不能靠模型自称“已确认”跳过后面的G授权。

### 2.2 两份目标必须比较集合，而非数量

设：

- T：预约全部任务。
- U：HTTP结构化targetTaskIds。
- R：文本提取并解析到真实taskId的集合。
- M：本次允许移动/取消的目标。
- F=T−M：固定任务，仍参与后续合法性检查。
- C：当前可取消的SCHEDULED/WAITING任务全集。

当R和U都非空，要求R=U。两个集合条数同为1，不代表同一项。**真实连续节选**：

```java
if (!textTargets.isEmpty() && !structuredTargets.isEmpty() && !textTargets.equals(structuredTargets)) {
    UUID clarRunId = persistClarificationRun(actor, tenantId, sessionId, snap, commandId, previewFingerprint, commandGuard, commandResult,
        "SCOPE_CONFLICT_TEXT_VS_STRUCTURED");
    return new PreparedChangeResult(clarRunId, sessionId, appointmentId, snap.version(),
        ChangeIntent.CLARIFY, action, ChangeStage.NEEDS_CLARIFICATION, null, null, List.of(),
        "SCOPE_CONFLICT_TEXT_VS_STRUCTURED", false);
}
```

例如文本选T2，页面传T3，即使都是一项，也产生零可执行变更计划的澄清；不得用结构化字段静默覆盖原话。重复ID、未知别名、他约任务也拒绝或澄清，不通过去重后悄悄忽略错误来扩大授权。

### 2.3 当前支持的变更范围

|动作|真实准入|遇到不符合时|
|---|---|---|
|RESCHEDULE|M非空，任务属于本预约，各项SCHEDULED且不处于AT_RISK|明确冲突/澄清，不移动已执行或现场候诊事实|
|CANCEL|明确ALL_REMAINING；所有已给目标集合等于非空C；预约任务中无IN_SERVICE或AT_RISK阻断|部分取消/未明确全集先澄清，不自动扩大|
|STOP_RUN|停止具体执行会话，保护正式预约|多个活跃会话无法唯一定位时澄清|
|QUERY|只查询/解释现状|不生成可执行取消或改约|

本例T1完成、T2/T3均SCHEDULED且无风险时，合法取消的目标是{T2,T3}，T1固定；“只取消T2”不能偷偷变成取消{T2,T3}。合法改约T2则M={T2}、F={T1,T3}，新方案不能挪动F为自己腾位置。

AgentChangeAuthStateMachine负责目标状态检查；最终模块4事务还会重验，因为预览时SCHEDULED的任务在提交前可能已经签到、开始或进入事故风险。前置通过不是永久授权。

## 3. 普通预约也要恢复原来的硬条件

### 3.1 数据从哪来

正式入口先验证本人拥有appointment及expectedAppointmentVersion，再读真实ApptSnapshot、任务/资源/规则和日期上下文。新单的sourceRun不是必需来源，普通预约的原Plan与变更历史才是权威条件来源。

PatientConstraintCodec的v2保存具体项目窗口、设备/人员集合、同日/跨日、截止、机构时区等，及规范摘要。只有“必选设备数量=1”却没有设备ID的旧数据，不能恢复成“任意设备”。

历史读取顺序：

```text
booking_hold.plan_id → 初始schedule_plan.constraints
  → 全部APPLIED RESCHEDULE appointment_change.constraints
  → 按result_version升序合并
  → 与本次目标及新提议形成有效条件
```

关键**真实SQL节选**：

```sql
SELECT result_version, constraints::text AS cjson
FROM appointment_change
WHERE tenant_id = ? AND appointment_id = ? AND action = 'RESCHEDULE' AND state = 'APPLIED'
ORDER BY result_version ASC
```

不能按applied_at或随机UUID猜哪次最新，也不能只LIMIT 1而丢失另一项在更早局部改约中设定的硬要求。任一需要的历史层不可恢复时返回HISTORICAL_CONSTRAINTS_UNRECOVERABLE，不假装空条件。代码对明确识别的旧空变更条件格式有特定兼容处理，这不是任意坏JSON都能忽略。

### 3.2 当前合并是有规则的保守恢复

历史层按result_version处理：同项窗口使用后来有效的非空窗口；设备/人员要求取交，空交集阻断；同日要求累积，跨日许可保守合并；截止取有效更紧值。未触及项留在映射中。

本轮新输入也要结合历史：

- 没重提甲设备，历史要求仍保留。
- 一般新设备要求与历史求交；交集空明确EQUIPMENT_CONFLICT_WITH_HISTORY。
- 明确“改用/换成/更换为”时，只替换目标项的患者设备选择，机构能力/资质/兼容规则仍不变，随后必须展示并授权。
- 无显式换日期时，新时间窗与仍适用的历史窗取交；空交集返回WINDOW_INTERSECTION_EMPTY，不能用subWin=null当无限制。
- 显式改日期会按新当地日重建相应窗口，并按实现处理历史截止是否仍适用；未明确的同日/跨日限制不会自动放宽。

实际空交集保护的**真实节选**：

```java
if (intersected.isEmpty()) {
    return new ConstraintBuildOutcome(true, "WINDOW_INTERSECTION_EMPTY", null);
}
perItemWin.put(itemId, intersected);
```

要留意两种“下午”：本章改约提议目前映射13:00～18:00、上午08:00～12:00；第四章长期展示偏好的AFTERNOON为12:00～18:00。它们是不同用途的当前定义，不是统一医学营业规则。相对日期在变更构约时按PG快照asOf与机构时区解释；正式API外层七天包络仍有自己的构造方式，不由此宣称任意时区/DST全部验证。

历史设备层层求交也可能较保守：一层eq1、后来显式替换层eq2，在下一次恢复时有形成空交集的路径。因此教材不宣称任意多次相异设备替换历史都已完整支持；这是本轮静态边界，未新跑负例或修复。

## 4. 变更预览为何分Stage A和Stage B

### 4.1 真实链路

```text
AgentPatientExecutionController：本人提交已有预约、版本、原话、目标
 → AgentPatientExecutionService.prepareChange
 → 原登录/全局命令键/预约归属版本检查
 → AgentChangeExecutionService.startAndPreviewChange
 → Python受限提议 + Java范围裁决 + 历史条件恢复
 → Stage A：保存INIT Run及命令定位（或持久澄清）
 → 事务外AppointmentChangeService.prepareChangePlansOutsideTx
 → Stage B：短根事务复核版本、原子登记AGENT变更候选/账本/Checkpoint
 → PREVIEW_READY，正式预约未变化
```

Stage A让“请求被接收但预览还没完成”有持久定位；Stage B将候选组与预览状态一起提交。求解不持写锁，候选为空/超时/受限等不伪造可用方案，也不写正式预约。INIT/202不是预览成功，不自动授权下一步。

原命令重放读取已登记结果，不能因为预约后来升版就把已完成历史请求变成另一次预览。命令必须和它的首个持久效果同事务；Stage B仍会重验当前预约版本，不能把过期快照当现约。

### 4.2 appointment_change是预览和事实历史的共同载体

|实际字段|类型|为什么要保存|
|---|---|---|
|appointment_id、hold_id、principal_id、patient_id|uuid|定位真实预约、承诺及归属|
|action|varchar(16)，RESCHEDULE/CANCEL|动作语义，不由任意工具名决定|
|expected_version、result_version|bigint，后者可空|原预约版本与成功后的结果版本|
|old_snapshot、new_snapshot、constraints|jsonb|原新任务安排及有效条件|
|affected_task_ids|jsonb数组|精确目标，不拿条数代替身份|
|group_id、rank|uuid、integer|候选组及1～5名|
|plan_digest、expires_at|varchar(64)、timestamptz|内容与有效期绑定|
|state|varchar(16)，VERIFIED/APPLIED|预览或已生效|
|purpose、agent_run_id|后续迁移扩展的用途/uuid|AGENT预览与普通/其他用途隔离|

V45建立表，V56扩展AGENT用途及Run复合引用；内容有不可变保护。普通改约提交不能消费AGENT预览，Agent提交须同时匹配execRunId。这里的optionId指appointment_change.id，不是schedule_plan.id，也不是显示名次。

reason只保存AGENT_RESCHEDULE/AGENT_CANCEL白名单原因，sourceDigest绑定有效结构化条件摘要，不保存患者原句。旧记录里曾发生把原话写入reason，后续整改已明确；不能照早期日志教学。

## 5. 患者真正同意什么：P、V与一次性G

变更视图必须来自old_snapshot/new_snapshot中的真实tasks，列明目标项、固定项、旧新服务时间/资源、差量及取消范围，不能读错字段slots后给空白占位。06-r2曾修正这个差异。

三类绑定：

- P（CHANGE_SOURCE_V1）：原预约/任务及版本、M/F、机构规则、有效条件、包络等来源。
- V：具体旧新视图，患者看到的差异。
- G（AG_CHANGE_V1）：P、V、动作、changeId/planDigest、actionId、阶段版本、原登录和期限。

G的**真实节选**：

```java
String grantDigestG = AgentChangeAuthStateMachine.computeChangeGrantDigestG(
    meta.sourceDigestP(), viewDigestV, action,
    chRow.changeId(), chRow.planDigest(), actionId, run.stageVersion(),
    authSess.sessionRef(), boundExp);
```

G只授权这一个变更，不能用新单H/C替代，也不能把取消G用于改约。改变目标、日期、资源、旧预约版本或展示内容，应重新生成预览/挑战，不修改已经签发的绑定。

当前正式交互与前章共用challenge机制：challengeId就是正式actionId；E取请求120秒上限、原登录/对象期限及适用冻结业务截止最小值，并规范到PG微秒。改约同时考虑原项目改约提前量和新时段最小提前量；取消按实际受影响项取消提前量，不能用已经完成的无关项伪造更宽截止。

接受时在锁内核验P及对象绑定、重算V/G，ACCEPT、agent_booking_action AUTHORIZED、工具INTENT、Run/Job及agent_execution_command在同根T1提交。拒绝只记录拒绝，不改变预约；任何末尾命令插入失败，首个效果也须回滚。正式服务不依靠模型声称“用户同意”。

内部阶段常为PREVIEW_READY→AUTHORIZED_INTENT→CHANGE_APPLIED；领域模型有AWAITING_EXPLICIT_CONFIRMATION/RECONCILING等，不要求每个请求都把所有枚举状态落库。对外成功改约映射CHANGED，取消映射CANCELLED，STOPPED又是另一含义。

## 6. Probe、尝试票据、TB和T2

### 6.1 变更多一张票据表

第五章已解释“先查正式回执再决定新写”。变更还要求一次fence只使用一张持久票据，防同代次反复进入TB。

V56建立agent_attempt_ticket：

|字段|实际类型|作用|
|---|---|---|
|tenant_id、run_id|uuid|归属执行Run|
|action_id|varchar(128)|精确授权动作|
|attempt_no|integer，1～3|有限业务尝试|
|fence|bigint≥1|本次执行代次|
|created_at|timestamptz|预扣事实时间|

关键**真实DDL节选**：

```sql
PRIMARY KEY (tenant_id, run_id, action_id, attempt_no),
UNIQUE (tenant_id, run_id, action_id, fence),
FOREIGN KEY (tenant_id, run_id, action_id)
    REFERENCES agent_booking_action(tenant_id, run_id, action_id)
```

票据有append-only触发器。Probe与Reserve在独立短事务：已有匹配回执则不扣票；否则递增business_attempts并插入票据，最多3次。TB失败不退款；同一fence已经领过票会FENCE_TICKET_ALREADY_USED，需合法对账或新代次，不让旧调用重入TB。

工具名CANCEL_APPOINTMENT与正式operation_receipt.operation_type='CANCEL'不同，Probe必须对应当前动作及booking_key。旧H回执不能冒充当前取消或确认的结果。

### 6.2 TB复用模块4，不能先取消再新约

真实调用内核的**连续节选**：

```java
ChangeCommitCommand cmd = new ChangeCommitCommand(
    action.changeId(), chRow.planDigest(), action.expectedVersion(), action.bookingKey());
ChangeCommitResult cr = changeService.executeCommitInTx(
    txJdbc, self, actor, tenantId, action.appointmentId(), opType, cmd, "AGENT", execRunId, p -> {});
```

该调用仍在身份根事务中。它重验当前预约、任务/医疗事实、规则、版本、患者/资源冲突、数量和AGENT用途，原子更新安排。不是HTTP调用一次取消再调用一次预约，中间没有“原约已经丢了、新约还未成”的空窗。

业务内核写完后，授权末端消费还须同时匹配原登录有效、票据fence、Job owner/fence/lease、有效期及CHANGE_EXECUTION阶段。受影响行数不是1，**整个TB回滚**；不仅回滚一行Agent授权，而是连同预约变更、分配、余额、正式回执和事务事件一起回滚。

当前消费SQL中的**真实连续节选**：

```sql
AND t.tenant_id = a.tenant_id AND t.run_id = a.run_id AND t.action_id = a.action_id
AND t.fence = ?
AND j.tenant_id = a.tenant_id AND j.run_id = a.run_id
AND j.state = 'LEASED' AND j.owner = ? AND j.fence = ? AND j.lease_until > clock_timestamp()
AND r.tenant_id = a.tenant_id AND r.id = a.run_id
AND r.run_kind = 'CHANGE_EXECUTION' AND r.booking_stage IN ('AUTHORIZED_INTENT', 'RECONCILING')
```

这只是末端UPDATE的一组条件，完整语句还含AUTHORIZED、期限、原登录和次数检查；不能复制本节局部条件就声称实现了全部门禁。

### 6.3 T2核回执，不靠阶段猜成功

T2先审计operation_receipt与appointment_change：appointmentId/changeId/action必须匹配，change为AGENT/APPLIED，result_version必须等于授权expectedVersion+1，授权CONSUMED且result_ref准确指向change。随后更新工具结果、Run、Checkpoint和Job，末端再验栅栏。

版本审计的**真实节选**：

```java
long expectedResVer = action.expectedVersion() + 1;
if (rec.resultVersion() != expectedResVer || chRow.resultVersion() == null || chRow.resultVersion() != expectedResVer) {
    throw new ChangeAgentException(409, "CHANGE_VERSION_AUDIT_FAILED",
        "Expected exact result_version=" + expectedResVer + " got receipt=" + rec.resultVersion()
            + " change=" + chRow.resultVersion());
}
```

错回执/缺回执/授权未消费/对象不一致属于待核异常，不盲重做。TB已提交但T2前退出时，旧约实际已合法变更新版本；Run可能仍AUTHORIZED_INTENT，恢复应查回执再补Agent结果，而不是再改一次。

普通命令重放在无回执时返回202待核，不自动重新写；显式RECOVER才能沿原授权、期限、票据和租约继续。GET/SSE仍只读。原登录失效、新登录或旧版本都不能把恢复变成新授权。

## 7. 为什么原约能保住：净差量而非全量释放

### 7.1 区间的保留、释放、新增

对每个患者或容量单元主体k，旧目标占用O、新目标占用N：

\[
K=O\cap N,\quad R=O\setminus N,\quad A=N\setminus O
\]

O=K⊎R，N=K⊎A。这里⊎表示不重叠并集。先检查新安排内部重叠，再合并区间，避免集合并集把同资源重复使用掩盖掉。

合成例：同一设备，O=[10:00,10:30)，N=[10:20,10:50)。K=[10:20,10:30)，R=[10:00,10:20)，A=[10:30,10:50)。只向候补报告R，不能把整个O宣传为释放；10:20～10:30仍属于同一合法承诺。

AppointmentChangeDiff计算的**真实连续节选**：

```java
List<TimeInterval> retained = intersect(mergedOld, mergedNew);
List<TimeInterval> released = subtract(mergedOld, mergedNew);
List<TimeInterval> added = subtract(mergedNew, mergedOld);
subjectDiffs.put(k, new SubjectIntervalDiff(k, retained, released, added));
```

区间是半开语义，10:30相邻可接续；设备准备/清理/缓冲决定实际O/N，不能只比较患者服务时间。

### 7.2 数量加回只是试算，不是提前归还

每个库存/配额桶，容量C、当前持有H、已用U，旧目标量o、新目标量n：

\[
freeForSolve=C-H-U+o,\quad \Delta=n-o,\quad H'=H+\Delta
\]

例如C=10、H=6、U=1、o=2、n=3：当前账面空3，为目标重排的试算额度5，净增加1，提交后H'=7；没有实际释放数量。若n=1，则净释放1，H'=5。

+o允许在求解时重用自己的旧权利，不是把o先从数据库释放给别人。没有成功TB时，H仍为6、旧区间及固定项不变。检查新需求不足、末端版本/权限失效或数据库故障，都不能产生半成功。

对于取消，目标新集合为空，释放合法未执行部分；已完成/消耗事实不回滚，也不能退款成“未用过”。保留历史Hold/任务和变更记录，不能物理删除来伪装检查从未发生。

### 7.3 净释放如何接上候补

模块4内核只在真实released区间或releasedQty非空时同事务写ResourcesReleased Outbox；随后复用RabbitMQ/Inbox/候补Worker。当前源码的**真实节选**：

```java
if (!releasedUnits.isEmpty() || !releasedQtys.isEmpty()) {
```

因此同主体区间完全保留且数量不减时，不制造一次假释放。发布确认不等于候补成功，Agent也没有直接操作候补邀请的权限。模块5展开链式补位，本章只解释合法释放从哪里来。

## 8. 三种“取消”必须分开讲

|说法/动作|真实对象|结果|
|---|---|---|
|取消本次会话/不用改了|Agent执行Run|停止未提交后续动作，原正式预约不变|
|拒绝本次变更挑战|OPEN挑战|不授予G；预览不生效|
|明确取消全部合法剩余检查并授权|正式appointment及C集合|模块4原子取消合法剩余项，保留执行事实|

STOP实际查已有正式回执：若变更已经提交，即使T2还没完成，也返回ALREADY_APPLIED_PROTECTED，不逆转业务。不允许用“停止”来撤销一个已经生效的改约/取消。未提交授权可置REVOKED、INTENT置STALE，Run STOPPED/Job DONE；原appointment、资源、余额不因STOP改变。

自然语言STOP_RUN在当前会话找活跃变更Run：0个可无操作返回，1个停止它，≥2个需指定具体会话，不随便停第一条。正式controls接口有明确executionId；服务级自然语言停止路径与它不能混为同一种寻址。

部分取消会澄清，不代表系统接受了任意子集取消。若希望扩大这一产品范围，需要负责人确认及新方案，不由B改教材就宣称实现。

## 9. 成功、失败和崩溃的数据变化

用**合成预约P v1、T1固定、T2目标**说明；不把不同测试ID拼成一次真实运行。

|阶段|Agent/预览|正式预约数据|
|---|---|---|
|解析到冲突目标/空窗口|NEEDS_CLARIFICATION，零可执行预览|P v1、T1/T2及分配/余额不变|
|Stage A后进程退出|INIT+命令定位|仍P v1，没有G|
|Stage B成功|AGENT appointment_change VERIFIED；PREVIEW_READY|旧约完整，不提前释放|
|拒绝G|challenge REJECTED，无新正式动作消费|仍P v1|
|接受G、票据已预扣，TB失败|授权/意图已存在，票据/次数保留；错误待处理|P v1、旧日程/分配/余额保持，零部分新安排/正式回执|
|TB成功，T2前崩溃|action CONSUMED，Run可能仍AUTHORIZED_INTENT|P v2，change APPLIED/result_version=2，正式回执及真实净释放已提交|
|RECOVER对账后|CHANGE_APPLIED，对外CHANGED|仍P v2，同一回执，不再升到v3|
|之后另一次合法全剩余取消|新的预览/挑战/G和业务键|P v3，合法剩余项取消，释放对应承诺；历史执行事实保留|
|STOP一个尚未提交的变更|STOPPED、未消费授权撤销|P与已承诺事实不变|

实际存在并发时，表单改约或事故AT_RISK可能先赢，Agent原expected_version或状态就过时；必须重新预览/授权，不能自动把G套到新版本。INT-05真实组4先因“取消其中一项”澄清，再明确目标改约v1→v2，再合法取消v2→v3，与这张合成表分别引用。

## 10. 真实测试证明到哪里

本轮只核对测试和最终证据，没有重新执行：

|场景|最终已有构造与断言|不能外推什么|
|---|---|---|
|文字/结构化范围|“只取消第二项”+全量ID、文字第二项+结构化首项，未知/重复ID|零可执行计划澄清，不是完整任意中文理解|
|历史条件/空交集|更早乙设备存在仍守甲设备；次日/上午窗交集空；多次局部改约历史不可解码|不是所有任意历史替换链都已完备支持|
|真实候选/最终DB|AgentChange04R3E2EIT的34场景核实际日期/时段/截止/units，选rank2后查hold_item/allocation；同评分器负控|早期32场景只看候选非空的证据已不足以代表此结论|
|独立生产算法Oracle|seed=808042的1000原始小域送生产DFS及独立枚举：256可行/744不可行、256最优及Top-K匹配、违规0；5负控被同评分器捕获|r2“417 exactOpt”其实只数可行实例，不能沿用为算法匹配率|
|Stage A/B回滚|注入保存/最终命令异常，校验Run、候选、事件等原子结果与重放|INIT不当作已预览/已预约|
|双向真实锁竞争|STOP与TB、表单与Agent等控制双方获胜，第3连接pg_blocking_pids观测|早期并发起跑5次同一方向不代表双向覆盖|
|尝试/回执恢复|旧fence重入票据被拒、Reserve后TB回滚不退款、第三次已提交仍能对账|不能承诺永久自动恢复或无限重试|
|正式交互最终矩阵|06-r2 4动作×5窗口×3=60异常注入，G改约/取消是其中两类；另4真实子JVM崩溃分别统计|不把60样本全部称OS进程崩溃|
|真实净释放候补|AgentChange04R3E2EIT的真实RabbitMQ→候补Offer，核真实释放及重复无额外效果|不表示Agent获得候补写工具或完整模块5重新验收|
|模块7证据消费|实际事故报告/分析/资源恢复/工单动作，真Agent改约证据能关案、伪造行拒绝|不是单独复制一条EXISTS SQL就算真实集成|
|正式整服|INT-05歧义澄清、拒绝保v1、明确目标改约v2、取消v3及PG分配/余额审计|本地Python，未跑本轮R5或前端联调|

原04-r3记录又在05追加了“只读最新历史层→读全部层”“多活跃Run STOP消歧”“评测falseRejects和真实双向锁竞争”等整改。章节以这些后续事实为准，不能按首次完成时间拼接成最终架构。

当前仍有边界：Agent改约预览没有候选时，方法可能返回CHANGE_PREVIEW_INFEASIBLE，具体受限/超时信息要看实际结果；教材不把名字等同全连续域无解。历史恢复保守交集、受限语言、API七天包络和未全面验证的分类预算等不因本章完成消失。03/04/06各原失败及窄复验保留，不宣称一次全绿。

领域测试入口示例（仓库根，**本轮NOT RUN**）：

```powershell
./backend/mvnw.cmd -B -ntp -f backend/pom.xml -pl medslot-domain "-Dtest=AgentChangeProductionOracleTest" test
```

真实PG/HTTP/Python/RabbitMQ/子JVM与Linux按对应原记录隔离命令复验；纯Oracle不能代替事务故障测试。本轮仅静态检查链接/连续节选、独立集合/区间/数量算例和diff，没有新增实测性能或修改业务。

## 11. 接下来如何理解大模型提议

至此，新单、改约和取消的关键边界是：模型可以提议，Java决定范围和规则，用户确认具体对象，权威根事务决定是否生效，回执决定恢复时相信什么。停止会话不撤销业务，失败保旧不等于所有输入都能成功。

第七章将解释DeepSeek提议校验与离线业务回放，区分正式本地提取器、真实采样包、受控回放和完整R5，不调用新模型来替代已有证据。

## 溯源

- [模块8取材指南](../../项目设计/模块8智能预约教学阅读指南.md)、[改约取消设计及后续修订](../../项目设计/智能预约本人改约取消授权与结果恢复.md)、[04-r2/r3与后续勘误](../../验证记录/D-M08-04-智能预约本人改约取消授权与结果恢复.md)、[06-r2](../../验证记录/D-M08-06-本人新单与变更的显式授权交互及权威结果恢复.md)、[INT-05](../../验证记录/系统联调-D-INT-05.md)。
- [正式执行Service](../../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/agent/AgentPatientExecutionService.java)、[变更Service](../../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/agent/AgentChangeExecutionService.java)、[变更授权状态机](../../../backend/medslot-domain/src/main/java/com/medslot/domain/agent/AgentChangeAuthStateMachine.java)、[PatientConstraintCodec](../../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/booking/PatientConstraintCodec.java)、[权威变更内核](../../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/booking/AppointmentChangeService.java)、[净差量](../../../backend/medslot-domain/src/main/java/com/medslot/domain/scheduling/AppointmentChangeDiff.java)。
- [V45](../../../backend/medslot-infrastructure/src/main/resources/db/migration/V45__appointment_change_and_cancel.sql)、[V56](../../../backend/medslot-infrastructure/src/main/resources/db/migration/V56__agent_change_execution_and_attempt_tickets.sql)、[V58](../../../backend/medslot-infrastructure/src/main/resources/db/migration/V58__agent_patient_execution_challenges_and_commands.sql)。
- [生产算法Oracle](../../../backend/medslot-domain/src/test/java/com/medslot/domain/agent/AgentChangeProductionOracleTest.java)、[真实变更r3测试](../../../backend/medslot-server/src/test/java/com/medslot/server/agent/AgentChange04R3E2EIT.java)、[正式交互/60窗口测试](../../../backend/medslot-server/src/test/java/com/medslot/server/agent/AgentPatientExecution06E2EIT.java)。


后续正文：[第七章：DeepSeek提议校验与离线业务回放](第七章-DeepSeek提议校验与离线业务回放.md)。
