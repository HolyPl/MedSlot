# 第五章：多约束候选生成与DAG传播

下一篇：[第六章：自研组合调度与搜索剪枝](第六章-自研组合调度与搜索剪枝.md)。

核对日期：2026-12-16。模块3，F05-02～09/11/14，C3候选编译，承接C2精确域。本轮只编写教材，业务、数据库及性能测试NOT RUN。依据当前OrderCandidateFacade、FiniteOrderModel、DagConstraintPropagator和D06验证；现有源码还扩展了改约/候补分支，本章聚焦普通患者整单查询，不把这些扩展自动算成本章验收。

建议与[第二章：精确区间](第二章-精确时间区间与多资源共同可用性.md)一起阅读。必要前提是：已授权任务单、冻结规则和五类权威事实来自同一PG RR快照；读取事务结束后才计算。每个合法组合/具体unit映射已经有精确闭起点域，且完成单项数量初筛。现在要把这些连续集合编译成求解器能处理的有限选项。

## 1. 患者提出条件后，系统究竟要生成什么

合成患者小林需要检查A和B，A持续20分钟，B持续15分钟，A结束至少10分钟后才能做B。患者要求11:00前全部结束，设备E1/E2任选其一，希望优先用E2。机构规则仍决定设备资质、组合、服务时长和资源占用偏移。

一个候选选项表示“一项检查、一个确切服务起点、一个合法最终资源组合和具体unit映射”，整单方案则必须为每项选一个选项。不能把选项数多当作已经有完整方案，也不能为了排得下删除检查。

连续起点域可能包含数十亿个微秒。全部展开再做笛卡尔积不可行，因此分为：硬条件过滤、必要依赖传播、有界选点、有限域求解和独立验证。前三步是在构造问题，第六、七章才解释如何搜索完整安排。

## 2. 输入来自三处，不能互相覆盖

|输入|实际数据来源|本层如何使用|
|---|---|---|
|必做条目、具体依赖|V38任务单修订/规则绑定/依赖|按itemId建任务，重复同项目也不能合并条目|
|时长、偏移、合法组合、消耗与政策|不可变发布规则及当前安全事实|重建真实安排，不能采用客户端声称的时长或余额|
|患者硬条件与软偏好|PatientConstraintInput，经本人HTTP解析|在机构许可范围内缩小域、计算代价|

当前`requiredStaffIds/requiredEquipmentIds`按集合交集非空判断：指定{E1,E2}表示最终选择至少命中其中一个；不是要求同时使用E1和E2。未提供映射表示该项没有此限制；显式空集合表示不可能满足。检查本身需要几台设备，由冻结需求决定。替代后用最终资源ID检查，不能借原资源ID满足指定。

软偏好不命中仍可合法，只增加代价。空偏好集合当前不增加罚分，与空硬指定含义不同。允许替代需要机构定向许可及用户显式授权，不能因用户偏好某设备就自动扩大机构组合。

## 3. 数据库与内存模型怎样衔接

本层不建数据库候选行、不写资源占用；读取后的计算输入/输出主要在内存。真实表子集如下，完整权威读链见第一章：

|表|关键字段与类型|关联理由|
|---|---|---|
|exam_order_revision|tenant_id/order_id uuid，revision bigint|确定同患者订单的完整修订，不能拼接两次修订|
|exam_order_rule_binding|item_id/exam_item_id/rule_ref uuid，revision bigint|将具体条目绑定精确发布内容；联合租户/订单/修订/条目标识|
|exam_rule_snapshot|id uuid，source_version bigint，payload jsonb，digest及生效时间|冻结规则与摘要，不能用当前草稿替换|
|exam_order_dependency|item_id/prerequisite_item_id uuid，min_gap_seconds integer|连接具体检查实例，而不是项目名称|
|stock_balance/quota_balance|余额计数与version bigint|编译共享数量桶，整单总量仍需检查|
|schedule_plan|canonical_plan/constraints jsonb，snapshot_digest/domain_id/plan_digest varchar(64)|只在完整求解并复核后由另一个短事务登记，不在选点时写入|

门面从当前修订读取规则绑定的真实SQL主体是：

```sql
SELECT b.item_id, b.rule_ref, s.digest
FROM exam_order_rule_binding b
JOIN exam_rule_snapshot s ON s.tenant_id = b.tenant_id AND s.id = b.rule_ref
WHERE b.tenant_id = ? AND b.order_id = ? AND b.revision = ?
ORDER BY b.item_id
```

参数是可信租户、本人订单和期望修订；本人入口先检查归属。数据库复合键和不可变规则保护引用，候选编译还要检查来源完整性。相同ruleRef不允许偷换payload，不同item即使引用同一规则也必须各有任务。

`FiniteOrderModel`中，TaskSpec保存taskId及options；CandidateOption保存choiceId/taskId、相对窗口原点的整数微秒起点和时长、机构开始/结束日、患者IntervalMicros、unit区间Map、数量需求Map和softPenalty。DagEdge保存前后任务与微秒间隔。OrderProblem携带domainId、全部任务/边、桶余额、同日条件及硬窗口。

另有`ChoiceBinding`保存选项对应的真实item、ruleRef/digest、组合/替代、unit、绝对服务及占用时间、资源/配额版本。这是将求解器局部编号还原成真实安排的依据，不能根据编号c1猜测资源。

## 4. 先把用户窗口缩成起点域

若一项检查精确可开始集合为R，服务时长d，用户允许服务窗口为[L,U)，合法起点是：

\[
R'=R\cap[L,U-d]\cap(-\infty,latestEnd-d]
\]

允许窗口可以有多个，先对各窗口缩时长，再取与R的交。不能只检查开始落在窗口里而让服务结束越界。患者完整占用仍受上游总窗口与冲突约束，不能因这一步只缩服务时长就忽略患者准备/清理。

例如A原域[09:00,10:30]，服务20分，允许[09:10,10:00)，最晚结束09:50，则变成[09:10,09:30]。端点09:30合法；09:30:00.000001结束超过截止1微秒。

当前代码用TimeInterval暂存闭起点，将[L,U]编码成[L,U+1µs)，避免单点丢失；这不是把真实资源占用也扩长1微秒。真实窗口缩减节选：

```java
Instant maxS = w.end().minusSeconds(durSec);
if (!maxS.isBefore(w.start())) {
    shrunk.add(new TimeInterval(w.start(), maxS.plusNanos(1000L)));
}
```

后续还按机构日检查同日条件；禁止跨日和“每项服务不能跨午夜”并非同一个命题。当前sameDayRequired会过滤单项服务跨当地午夜，整单strictSameDay再约束各项日期，不能只讲其中一层。

## 5. 连续域上的DAG传播：只删除必不可能的边界

边A→B表示服务结束加最小间隔不晚于B开始：

\[
s_A+d_A+g_{AB}\le s_B
\]

设每项当前最早/最晚可能起点为e/l。前向传播提高后继下界，反向传播降低前驱上界：

\[
e_B\ge e_A+d_A+g_{AB},\qquad l_A\le l_B-d_A-g_{AB}
\]

多前驱取最大下界，多后继取最小上界。这些是必要条件：若B连最早前驱之后都排不到，就不可能；但边界满足不表示共享设备、患者和数量已经全部满足。

手算：A原起点[09:00,10:30]，dA=20分；B原起点[09:10,10:00]，gap=10分。前向将B下界升到09:30，反向将A上界降到09:30，得到A=[09:00,09:30]、B=[09:30,10:00]。

若A实际有两段[09:00,09:10]与[10:00,10:30]，传播上界09:30会使第二段被裁掉，但不能把中间空洞填平。门面当前先聚合各item最早/最晚界，循环沿边收紧，最多bindings.size()+2轮，然后与每个CandidateWork的实际分段裁切。它没有实现对每个分段的完整弧一致性或所有资源联合传播；有洞时界可能偏松，仍须后续候选/求解检查。

这是安全的保守裁剪方向：下界不应高于真正必要下界，上界不应低于真正必要上界。不能为了更强剪枝，把采样里最早点当成原连续域真正最早点。

## 6. 有限选项还会进行一次不同的DAG剪枝

`TieredOrderScheduler`调用`DagConstraintPropagator.prune`，输入已经是有限CandidateOption集合。它先检查硬窗口，按taskId稳定拓扑排序，未知端点或环抛异常；不能把环当成求解超时。

有限选项时长可以不同，因此前向使用前驱候选最早结束，而非随意取一份固定时长。真实节选：

```java
long minEnd = Long.MAX_VALUE;
for (CandidateOption opt : pre) minEnd = Math.min(minEnd, opt.endUs());
lb = Math.max(lb, Math.addExact(minEnd, e.minGapUs()));
```

反向使用后继最大起点减间隔，移除自身结束越界的候选。当前实现一次拓扑前向、一次逆拓扑后向，没有声称重复到所有有限域约束固定点。前驱/后继空域会传播空域，但任务对象保留，不通过删任务返回半张成功计划。

必要条件为何不会删除合法解：任何合法前驱的结束都≥该域最早结束，所以更早的后继必不合法；任何合法后继开始都≤该域最晚开始，所以更晚结束的前驱必不合法。这个结论限定在输入域内；采样漏掉真实可行点，有限域剪枝不能替它补回来。

拓扑排序大致O(V+E)，稳定优先队列另有log V开销；传播对各边扫描相关选项，需计实际候选量，不应把整个算法写成只与任务数有关。

## 7. 为什么要保留接续点，而不能只采两端和中点

合成分钟轴：患者已有占用到第3分钟，新检查B准备1分、服务3分、清理1分，第8分钟开始又有患者占用。B占用为[s−1,s+4)，合法条件是s≥4且s≤4，唯一解s=4。只采原始宽域0/5/10会漏解。

完整上游精确患者域若已编译好，这个例子可能直接收缩成单点；接续点策略的意义是保留边界关键时间，而不是允许忽略上游差集。当前门面收集患者忙段、偏好窗口、前驱最早接续点，患者边界公式真实节选：

```java
priorityPoints.add(pb.end().plusSeconds(pOff.beforeSeconds()));
priorityPoints.add(pb.start().minusSeconds(durSec + pOff.plannedAfterSeconds()));
```

每个hardDomain先取裁切后的左右端点，再加入落在段内的priorityPoints；跨度至少2秒加中点，扩域轮且跨度至少4秒加四分之一/四分之三点。这里是有限分层选点，不是不断二分直到枚举所有微秒。代码对不落段内的priority point直接忽略，不能把设计中的“吸附到最近合法点”写成全部已经实现。

当前偏移使用plannedAfterSeconds，即当前模型提供的计划后占用语义；不能照抄早期只有afterSeconds的签名。普通预约以外的候补分支另有释放见证种子，不在本章展开。

## 8. 轮转与扩域如何防止一组候选吃光预算

对一个item，每个CandidateWork（组合、unit和日期等映射）建立一个点队列。取各队列一个点，再循环，避免第一个组合的点占满所有名额；它不保证每个业务日和所有映射都被覆盖。

首轮perItemCap=32，第二轮128，总选项上限1024。当前实际每项上限还取：

```java
int maxPerItem = Math.min(perItemCap, Math.max(1, TOTAL_OPTIONS_CAP / Math.max(1, cfg.bindings().size())));
```

所以20项订单扩域轮每项至多51，不是每项都能128；无法覆盖的范围必须保留限制。扩域是用同一快照重建较大选点集合，不保证只是向旧集合追加。domainId绑定轮次和实际候选，不能复用旧编号结果。

调用方在本轮无结果或不足K且域标truncated、预算允许时进入下一轮；只提供有限次扩大，不重置整单截止。当前源码的truncated主要依据队列还有剩点或预算截断，而不是证明连续域每个微秒都已枚举。即使队列耗尽，仍可能只采了端点/中点，不能把truncated=false解释成完整业务时间域证明。

这项范围表达限制应保留为真实实现边界，不靠教材改字段含义。完整性至少分三层：权威输入读全、生成队列未截断、连续业务域是否穷尽。前两者成立也不自动推出第三者。

## 9. 编译时间、共享数量和偏好代价

候选的起点转换为相对windowStart的整数微秒；患者区间、每个unit含各自准备/清理的区间分别存储，不能用服务区间代替所有主体。

耗材余额键为S/consumableId，普通配额键为Q/bucketId。每个候选记录相应需求向量。两任务各耗2份、余额3，单项remainingStartDomains都非空，但选择两项的总需求4会超过3。这项约束必须由整单搜索与Verifier执行，不是靠DAG传播解决。

软罚分当前按三类谓词累加：偏好人员未命中+1、偏好设备未命中+1、服务未完整落在任一偏好窗口+1。例如偏好E2且09:00～10:00，E1的09:40～10:00候选罚1，E2的10:00～10:20候选也罚1；哪份更优还要看日期、等待、总跨度的分层目标。不是每个未选设备ID都单独扣一分，也不能用罚分弥补违反硬窗口。

当前quantity过滤和缺桶检查依赖上游完整性门；编译时发现必要桶缺失会跳过对应选项，不能把这个局部continue当成完整数据错误治理已经充分。后续原始事实复核还要重新检查实际需求和来源。

## 10. 摘要和绑定怎样防止局部编号串域

新一次搜索的c1可能指向09:00/E1，下一次c1可能指向10:00/E2。仅传task→c1无法证明来源相同。

snapshotDigest绑定租户/患者/任务修订、窗口、规则与事实版本；constraintDigest绑定硬软条件；domainId再绑定轮次、选项及其绝对映射，采用规范排序、长度前缀和SHA-256。VerifiedCandidate保存domainId/snapshotDigest，选择时核对同域，随后才能由ChoiceBinding还原真实Plan。

修改偏好、允许窗口、资源或采样轮次都可能需要新域。摘要不代替授权，也不能证明未读取的规则已经被检查。求解器输出先经有限模型Verifier，再从原始快照重建验证；最终预占锁内还要重验当前状态。

## 11. 实际链路与结果边界

```text
PatientBookingController → SchedulePlanService.generatePlans
 → OrderCandidateFacade.solveOrderAsPatient
 → 同连接RR配置/五源 → 结束读取事务
 → InternalAvailabilityEvaluator精确remainingStartDomains
 → 完整性门禁 → buildFiniteDomain
     最终资源硬过滤 → 窗口缩减 → 连续域边界传播
     → 关键点/轮转采样 → CandidateOption+ChoiceBinding
 → TieredOrderScheduler：有限域DAG剪枝、求解
 → 原始事实复核 → 有需要且允许时扩域
 → 已验证候选 → 另一个短事务登记Plan
```

合法候选是快照时刻的一份完整安排，不是预约已经成功。无结果时必须区分：缺源/超时UNKNOWN、已穷尽当前有限选项域的无解、采样/预算受限，以及版本陈旧。即使有限域求解器证明INFEASIBLE，也不能越过上述范围限制宣布患者全部授权日期均无解。

本层没有数据库写入，正常编译和编译失败都不会新增allocation、消耗预留或Outbox；新Plan仅在后续独立复核及登记事务成功后出现。新一次生成失败不能删除旧可选组。正式交易、候补和改约另有完整协议，不因本章复用同一方法就混作已验收。

## 12. 证据、当前限制与修改方法

|风险|核对的机制/证据|支持的有限结论|
|---|---|---|
|忽略关键接续点|D06 groupA_RealConstraintsContinuationExpansionAndSecurity|原记录输出continuation=09:04，偏好变化、跨日、联合库存反例及跨域重绑拒绝有真实证据|
|采样域与原始事实漏约束|双层Verifier和MultiConstraintDualPathE2EIT|有限模型合法仍须原始快照复核；不以同一模型自证完整业务|
|联合库存不足|S/Q需求向量及整单验证|逐项可行不能推出整单可行|
|传播漏删或误删|DagConstraintPropagator有限域必要条件、独立小域对照|必须比较传播前后所有合法排程，不能只测输出条数下降|

[D06原记录](../../验证记录/D-M03-06-多约束组合预约与双求解路径验收.md)记录相关真实PG/双路径专项退出0；1000组有限域独立Oracle也有记录，但不能外推为连续微秒候选生成完备性。当前代码已接入后续等待/改约模型，以上成绩按当时版本范围引用，本轮未重跑，未编造新通过数量、性能或外部Chat试讲结果。

应保留的实现差距包括：truncated不是连续穷尽证明；段界传播没有完整分段吸附/弧一致性；关键点策略不保证任意多资源接续点全部采到；部分构造循环也没有逐步检查统一deadline。后续应由实现角色按具体反例补验，B本章不改业务代码或降低原设计标准。

新增一个硬条件时，应同时考虑精确域过滤、选点、domain摘要、有限模型和原始Verifier；只在前端或某个求解器里检查不够。新增软偏好时，写清“一条谓词”如何计价，不能将其变为隐藏硬约束。练习可枚举A的分钟起点0～90、B的10～60，验证时长20和gap10条件下，传播前后合法二元组集合完全相同；练习与真正微秒/PG集成分开记录。

本章按8.4～8.6检查业务、数据库引用、真实SQL/代码、手算和异常范围。源码位于infrastructure/availability/OrderCandidateFacade及domain/scheduling/FiniteOrderModel、DagConstraintPropagator、TieredOrderScheduler；第六章将深入动态MRV、冲突位集、LIFO回退和Top-K，而不是在本章提前把选点当作搜索算法已经完成。
