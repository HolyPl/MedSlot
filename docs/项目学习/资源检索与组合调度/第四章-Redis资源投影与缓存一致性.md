# 第四章：Redis资源投影与缓存一致性

下一篇：[第五章：多约束候选生成与DAG传播](第五章-多约束候选生成与DAG传播.md)。

核对日期：2026-12-15。模块3「资源检索与组合调度」，F04-12及连续检索、C2，包含必要的C4事务事件应用。依据当前日片编解码、Redis Store、Retriever、Pipeline、门面及真实验证记录；本轮只改文档，没有重新运行PG、Redis、RabbitMQ或性能实验。

建议与[第一章：权威检索快照](第一章-从真实预约需求到权威检索快照.md)、[第三章：BitSet与精确性](第三章-BitSet时间索引与精确性保护.md)一起阅读；正文仍补齐理解本链路所需的事实、数据结构和事务摘要。这里解释可靠消息如何更新资源投影，模块9再讲通用可靠工作流，模块4深入预约写事务。

## 1. 一个设备被反复查询，哪些结果值得复用

合成案例：甲、乙两位患者都查询设备E的同一个容量单元u1。甲预占[09:01,09:31)后，PG里出现活动计划占用。乙不能因为旧缓存还显示空闲就获得这个时间；甲到期且回收提交后，旧缓存也不能一直把刚释放的时间藏起来。

如果每次都重新读取、传输并归并u1当天全部计划占用，热点资源会反复付出同样成本。因此本模块研究跨请求共享**u1在某UTC日、某权威日版本下的计划空闲集合**。

它不是缓存“乙能不能预约”：乙还可能有另一项预约，设备可能刚开始一场延误检查，人员可能被停用，耗材或普通配额也可能不足。这些信息分别属于患者、实际、安全和数量维度，不能塞进一份全用户共享结果。

当前仍需区分三种成果：

- 患者正式Plan入口默认精确C路径，不因Redis存在自动切流。
- 门面有显式F路径，已在隔离真实PG/Redis/MQ集成中验证。
- `UnitDayProjectionPipeline`没有注册为生产Spring Bean或常驻调度器，由隔离测试显式驱动；预约过期MQ Worker已接线，不等于这个资源日投影Worker也已自动运行。

## 2. 共享边界先决定键与版本

对键k=(tenantId,unitId,utcDay)，令H为该UTC零点至次日零点，PG中所有与H相交的活动计划占用并集为B：

\[
S(k,v)=H\setminus B(k,v)
\]

S是公共UNIT计划空闲，v来自`occupancy_day_version`。其版本和占用行必须在同一RR快照读取，业务写方必须同事务改变活动占用和推进版本。否则“同版本可以复用同内容”的前提就不成立。

|数据|是否放进共享日片|查询时如何处理|
|---|---|---|
|该unit的活动计划占用|是，编码其补集计划空闲|按本次PG期望版本取片|
|父资源日历、维护、状态、资质兼容|否|本次快照读取并重新检查|
|患者计划/实际冲突|否|每个患者独立读取、独立扣减|
|实际使用及清理保护|否|本次读取actual_usage，不能仅凭计划日版本复用|
|库存、配额余额|否|本次权威余额与整单数量约束|
|用户条件、规则绑定、Plan和授权|否|服务端本人范围及原始规则复核|

实际使用从昨天延续至今天时，即使今天计划日版本没有变化，仍会被PG实际源扣除。日片正确不表示当前完整可用性正确；二者需要组合。

UTC日用于稳定分片，每片恒为86400秒；机构政策日按IANA时区计算，夏令时可有23/25小时。一个机构业务日可能对应两份UTC片，不能把UTC分片日期拿去替代配额业务日。

## 3. F/P加精确残片，怎样无损保存非网格空闲

假设Δ=5分钟，UTC一天N=288格。第i格`G_i=[iΔ,(i+1)Δ)`：

- F[i]=1：整格包含于计划空闲S。
- P[i]=1：格内有空闲，但不是整格空闲；该格保存全部精确半开残片。
- F=P=0：整格忙。F与P不能同时为1。

解码集合为“所有F连续段还原的区间”与“所有残片”的并集，排序归并。目标是`Decode(Encode(S))=S`，不是仅保守近似。

### 3.1 手算一次09:01～09:31预占

UTC日内，09:00～09:05是格108，09:30～09:35是格114。u1只有忙段[09:01,09:31)，其余计划空闲：

|格|F/P|残片偏移（相对本格，秒）|
|---|---|---|
|107及更早完整空闲格|1/0|无|
|108|0/1|[0,60)，即09:00～09:01|
|109～113|0/0|无|
|114|0/1|[60,300)，即09:31～09:35|
|115及以后完整空闲格|1/0|无|

若只存F，09:31～09:35的合法时间会丢失；若把P整格当空闲，会放过09:30～09:31的冲突。一个格还可能有多个残片：忙[09:01,09:02)与[09:03,09:04)时，格108有[0,60)、[120,180)、[240,300)三个空闲片，不能只留首尾。

跨日解码后先归并相邻空闲，再扣服务时长和各主体偏移。不能在每个UTC片内独立扣时长，否则会漏掉跨午夜连续安排。

### 3.2 与第三章ALL/MAY有何不同

F/P表达UNIT的计划空闲时间；ALL/MAY表达某次请求里已经换算了时长/偏移的合法服务起点。P有精确残片，可以完整还原原空闲；MAY只是起点格上界，需要对应的精确起点列表恢复。两套位图都需要精确信息，但不能交换字段含义或把Redis F直接作为某检查的ALL。

## 4. 实际二进制格式与位序

`UnitDayPlanCodec`格式v1为大端：

|部分|真实内容及大小|
|---|---|
|固定头72B|magic 4、format 4、tenant UUID 16、unit UUID 16、epochDay 8、deltaMicros 8、N 4、version 8、fragmentCount 4|
|两张位图|F、P各ceil(N/8)字节；5分钟粒度各36B|
|残片|每条20B：slotIndex int 4、startOffsetUs long 8、endOffsetUs long 8|
|尾32B|此前所有字节的SHA-256|

本例两条残片，编码共72+72+40+32=216字节，未计Redis键、对象及服务端开销；完全空闲片176字节，不是36字节。编码最多65536字节，超过上限抛异常，不能丢掉残片硬塞。

真实置位代码：

```java
bytes[bitIndex >>> 3] |= (byte) (0x80 >>> (bitIndex & 7));
```

Redis每字节按高位优先编号，Java BitSet的直接字节表示不能原样替代。黄金向量{0,7,8,63,64}对应前9字节：

```text
81 80 00 00 00 00 00 01 80
```

对整份二进制值做GETBIT时，F位i的绝对偏移是72×8+i；P位还要加36×8。本例F108偏移684，P108偏移972。平时读取整片并在JVM解码，不逐位发Redis请求；GETBIT在此主要用于独立位序验证。

decode检查长度、magic/格式、租户/unit/日期/粒度/期望版本、SHA、F/P互斥、尾部填充位及全部P残片。残片必须有序、范围内且不重叠，每个P位都须有残片。未知格式或损坏不能当作整日空闲。SHA用于检测内容损坏，不是授权签名；`EncodedSlice.bytes`本身是数组，record不会自动深复制，调用方也不能在校验后随意修改。

## 5. 为什么用head指针、不可变data与19位版本

实际key由`UnitDayRedisProjectionStore`生成，namespace用于隔离环境：

```text
<namespace>:ms:c2:v1:{T|u|utcDate|deltaMicros}:head
<namespace>:ms:c2:v1:{T|u|utcDate|deltaMicros}:data:<ver19>:<sha>
```

head内容是`19位版本:64位十六进制摘要`，共84个ASCII字节。data保存完整二进制。花括号保留同片键的hash tag，但当前单机Redis验证不等于已验证Redis Cluster。

PG版本是正bigint，可能超过2^53。Lua用浮点数转换大版本会损失相邻整数的区分，所以不对版本使用tonumber，采用固定19位零填充字符串比较：

```text
0009007199254740992 < 0009007199254740993
9223372036854775807 是Long.MAX_VALUE
```

同长度非负十进制的字典序等于数值序；省略前导零就没有这个性质。TTL仍用数值，不能把“大版本不能tonumber”误解成所有参数都不能转换。

### 5.1 CAS拒绝怎样的覆盖

Store用一个Lua脚本比较head并发布：

|现有head与新片|结果|
|---|---|
|旧版本大于新版本|STALE，旧请求不得覆盖新head|
|同版本、不同摘要|CONFLICT，同一来源版本不应产生两份不同内容|
|同版本、同摘要|IDEMPOTENT，缺data则补写；已存在则续TTL|
|无head或新版本更高|先写data，再写head，返回PUBLISHED|

脚本真实比较片段：

```lua
if oldVer > newVer then
    return 'STALE'
elseif oldVer == newVer then
    if oldSha ~= newSha then
        return 'CONFLICT'
    end
```

发布尾部真实片段：

```lua
redis.call('SET', dataKey, dataBytes, 'EX', dataTtl)
redis.call('SET', headKey, newVer .. ':' .. newSha, 'EX', headTtl)
return 'PUBLISHED'
```

脚本在Redis内串行执行比较与切换，避免Java先GET再SET时被并发发布插队。Lua发生运行错误并不提供数据库式回滚，所以先data、后head；出错可能留下孤立data，但不能把没有准备好data的head当成功。

headTtl由调用方给出，门面当前300秒；dataTtl=headTtl+120秒。当前Store没有实现TTL随机抖动，不能把设计建议写成实际功能。TTL只回收缓存，**不释放PG预约**；版本丢失或缓存过期只触发miss/重建。

如果head过期，CAS不再记得历史最高版本，较旧发布可能重新建head。安全依赖读者继续与本次PG期望版本精确相等；不能仅凭CAS就宣称head永久单调。数据库恢复/环境切换也不能复用不明namespace假装版本仍在同一世代。

## 6. F路径怎样同时使用RR快照和事务外Redis

```text
受信身份与订单
 → 一次RR读取配置、患者/实际/数量、所需UNIT×UTC日版本
   （F路径跳过全量UNIT计划行）
 → 关闭数据库读取事务
 → Redis批读head，再批读对应data
 → 精确版本及内容验证
 → 完整片解码、重建计划忙段
 → 同批日历/实际/患者/数量计算
 → 组合候选与原始事实验证
```

`batchGet`分两阶段pipeline，集中发送head GET，再对版本相等者发送data GET；减少逐键串行网络往返，并不意味着服务器只执行一条GET。某head比本次PG新，也不能追着它拼上最新片；它不属于当前快照，只能视为miss。

版本0的键当前由门面跳过Redis：在已完整覆盖的稀疏版本协议下表示没有历史计划变化，可推导空计划忙集。它不是“Redis没数据所以全空”，也不是余额缺行可以补0的依据；绕过协议写占用而不推进版本会破坏这一前提，读侧不能单靠零版本证明这种违规从未发生。

实际门面`resolveFPathSlices`将解码freeSegments在整个UTC日取补集，构造内部`UnitBusy`供原精确Evaluator消费。该内部投影行不是新增PG allocation，也不包含其他患者身份。实际使用、患者和余额沿用同一原始RR输入重新过滤。

缺片时先允许公共重建。重建使用另一短RR读同日版本和计划，**只有版本仍精确等于原期望值**，才可把纯公共函数S(k,v)填回原快照。这个跨事务复用依赖所有计划变更同事务推进版本，不依赖两个事务asOf相同。

若仍不完整，门面最多一次完整重读：重新鉴权、配置和全部五源，不只读缺片，然后替换整份输入。真实节选：

```java
Pair reloaded = identity.withReadOnlySnapshot(readerActor, tenantId, ctx -> {
    Snapshot c2 = reloadReader.read(ctx, searchReq, budgets);
    AuthorityFacts f2 = AuthorityFactsReader.readInSameSnapshot(ctx, c2, windowStart, windowEnd, false);
    return new Pair(c2, f2);
});
```

不把旧区间、旧患者和新余额拼成一个快照。来源仍缺失或预算不足时保持UNKNOWN/失败；有限候选不足不等于全范围无解。

## 7. CompletableFuture与SingleFlight如何合并热点

32个请求同时miss同一片，不应都立刻重建。Retriever使用：

```text
ConcurrentHashMap<SliceVersionKey, CompletableFuture<DecodedSlice>>
SliceVersionKey = tenant + unit + UTC日 + 粒度 + 期望版本
```

第一个成功注册future的请求成为该键的leader，其余请求等待同一个future。future承载未完成、成功值或异常，让等待者不用重复工作；它不自动创建后台线程，当前leader在自身调用流程里完成批量PG读取。

当前有1024个在途键许可、最多4组并发PG重建。先找已有future，已有键跟随不再占新键名额；新键tryAcquire后putIfAbsent，竞争失败立即归还多占许可。真实节选：

```java
CompletableFuture<DecodedSlice> mine = new CompletableFuture<>();
CompletableFuture<DecodedSlice> raced = inFlight.putIfAbsent(svk, mine);
if (raced != null) {
    inFlightPermits.release();
    followerFutures.put(svk, raced);
    merged++;
    totalSingleFlightMerges.incrementAndGet();
} else {
    leaderFutures.put(svk, mine);
}
```

一次请求可能对键A是leader、对B是follower。它先批量建立自己赢得的全部键，再等待别人的键，避免两请求先互等对方工作。PG批读按租户分组读取版本与活动计划，释放RR事务后才写Redis。

每条退出路径都须完成自己赢的future并清理。真实finally核心：

```java
if (!e.getValue().isDone()) {
    e.getValue().completeExceptionally(new CancellationException("leader exited early"));
}
if (inFlight.remove(e.getKey(), e.getValue())) {
    inFlightPermits.release();
}
```

条件remove避免删掉另一代future；follower超时不取消leader，也不共享Actor、患者结果或RR连接。它仅合并公共片构建，每个业务请求仍单独授权和过滤。不同JVM的SingleFlight互不协调，不能宣称跨实例仅重建一次。

一次查询重建出正确片但Redis发布失败时，当前Retriever仍可以把从PG取得并解码的片返回给本次查询。这不是“Redis已经修好”，而是本次读取可由权威重建继续；后续请求仍可能miss。

## 8. 日版本与事件必须从真正的写事务产生

仅在测试里INSERT一个版本再手工append事件，只能证明管道组件，不能证明预约改变会自动发出正确失效通知。

当前`InternalBookingHoldService`真实预占、`HoldExpiryService`释放、`InternalFulfillmentService`完成失活计划时，都从实际占用日期集合推进版本并append；后续`AppointmentChangeService`也有取消/改约的版本事件入口，完整交易留模块4。Confirm/Start若计划不变，不虚增计划日版本；实际变化独立推进usage主体版本并由PG读取。

预占真实SQL节选，对每个去重的患者/UNIT日键执行：

```sql
INSERT INTO occupancy_day_version(tenant_id,subject_kind,subject_id,utc_day,version)
VALUES (?,?,?,?,1)
ON CONFLICT (tenant_id,subject_kind,subject_id,utc_day)
DO UPDATE SET version = occupancy_day_version.version + 1
RETURNING version
```

只有UNIT键加入公共日片变更集合。版本RETURNING后调用`appendUnitDayChangedEvents`，与allocation、余额、明细及成功回执使用同一业务事务/数据源。`TransactionalOutbox`要求已有事务，采用MANDATORY传播，不另起独立事务；事件写失败使业务整笔回滚，不能出现占用成功但没有对应版本/事件。

事件类型`UnitDayPlanChanged`，外壳schemaVersion=1、payloadVersion=1，payload包含part/parts与days(unitId,utcDay,version)。最多128键一块，完整信封最多64KiB。eventId由事件类型、租户、聚合类型/id、聚合版本、块号确定；重投不换ID。调用方须保证日期集合去重，不能把helper排序误当作它自动去重。

**聚合版本和日版本不是一回事。** 两个Hold各自version=1，都可能改变u1，后者日版本可能分别为103、104；同一聚合变更多块也可同聚合版本。消费者排序依据days里的每键版本，不拿aggregateVersion覆盖资源日版本。

## 9. Outbox到RabbitMQ：三个“成功”各代表什么

1. 业务提交成功：PG占用、日版本与Outbox事件已原子落盘。
2. broker确认且未return：发布侧可以条件标记PUBLISHED，尚未证明消费者完成。
3. Inbox与Pending提交成功：可以ACK，仍未证明Redis已更新。

当前投影发布方法直接在`UnitDayProjectionPipeline`实现RabbitMQ发布，复用`OutboxDeliveryStore`领取与token条件完成；**没有通过通用OutboxPublisher/RabbitOutboxTransport调用栈**。通用两类提供相同主题的其他实现，不能把它们列成这条实际链路的必经层。

投影publisher只claim受信tenant与UnitDayPlanChanged，批量最多64，租期默认10秒。Rabbit durable direct交换机`ms.c2.events.v1`，routing key=`unit-day.v1.<tenant>`，队列名由隔离prefix组成。消息持久化deliveryMode=2、mandatory=true、publisher confirm，同时按messageId记录basic.return。确认ack但路由不存在时仍可能return，因此只看confirm不够。

`OutboxDeliveryStore.published`的真实条件更新：

```sql
UPDATE outbox_event SET delivery_state='PUBLISHED',published_at=clock_timestamp(),
  lease_until=NULL,last_error_code=NULL
WHERE event_id=? AND delivery_token=? AND delivery_state='IN_FLIGHT'
  AND lease_until>clock_timestamp()
```

旧领取者token=7挂起，租约到期后另一发布者拿token=8；旧者回来即使收到broker确认，也不能凭token7改成本地成功。确认后标记前崩溃，允许同eventId重投，由Inbox幂等处理，不要求跨PG/MQ分布式事务。

按类型领取的投影publisher也不能阻止另一个无范围publisher抢走相同事件；运行装配必须划清订阅与领取范围。当前隔离测试的定向领取不能证明任意生产配置都不会抢领，未知事件类型不能无目的地标记发布成功。

## 10. 为什么Inbox之外还需要PG Pending表

如果消费时先写Redis再记录Inbox：Redis成功后进程崩溃，消息重来可能重复执行；反过来先记Inbox、ACK再写Redis：进程崩溃后消息被判已消费，但投影永远没更新。Redis和PG不能靠一个本地数据库事务原子提交。

本模块将消费的受保护副作用改成**持久化重建意图**：同事务写Inbox和Pending，提交后ACK；Redis留给可重复的后续重建。

|真实表及迁移|关键字段/类型和约束|为什么存在|
|---|---|---|
|`outbox_event`，db/outbox V2/V6|`event_id text` PK、`tenant_id text`、`envelope jsonb`；delivery_state text、delivery_token/attempt_count bigint/integer、租期/重试/发布timestamptz|信封身份受CHECK绑定；PENDING/IN_FLIGHT/PUBLISHED/FAILED及租约/发布时间一致，按待发/过期租约部分索引领取|
|`inbox_event`，db/outbox V10|tenant/consumer/event均text，联合PK；envelope jsonb、processed_at timestamptz|按稳定消费者判重；同ID异内容拒绝，不把另一消费者记录误当自己已处理|
|`inbox_delivery_failure`，同V10|tenant/consumer/message_key/body_digest text联合PK、failure_count integer、reason text|业务事务回滚后另记有限失败次数，防无限requeue|
|`unit_day_projection_pending`，V42|tenant_id/unit_id uuid、utc_day date联合PK；target_version bigint>0、attempts integer≥0、next_attempt_at/updated_at timestamptz、last_error_code varchar(64)可空|同租户unit复合FK；按next_attempt_at等索引且attempts<5，只保存未完成重建目标|
|`occupancy_day_version`，V40|tenant uuid、subject_kind varchar、subject_id uuid、utc_day date联合PK，version bigint|查询和重建的权威范围版本，不是消费进度|

注意Outbox/Inbox历史存储的tenant列是text，资源表是uuid；不要为了教程统一写成全uuid。Outbox迁移位于`db/outbox`，不是凭V42就推断全部消息表由V42创建。

`TransactionalInbox`先校验信封schema、可信租户/类型、头体eventId、JSON唯一键等，再插入Inbox。重复且同内容直接DUPLICATE；同ID异内容永久拒绝。Effect收到同事务JdbcTemplate，投影Effect只做Pending UPSERT，不访问Redis。

UPSERT真实核心：

```sql
SET target_version = GREATEST(unit_day_projection_pending.target_version, EXCLUDED.target_version),
    attempts = CASE WHEN EXCLUDED.target_version > unit_day_projection_pending.target_version THEN 0 ELSE unit_day_projection_pending.attempts END,
    next_attempt_at = CASE WHEN EXCLUDED.target_version > unit_day_projection_pending.target_version THEN now() ELSE unit_day_projection_pending.next_attempt_at END,
    updated_at = now()
```

目标103后迟到102不会降回102；更高105会重置重试，使新目标有机会恢复。提交前失败，Inbox和Pending都回滚，消息可重试；提交后ACK丢失，重投命中Inbox，不重复落副作用。失败达到上限则拒绝该投递，不无限循环。

## 11. Pending重建怎样处理跳版和崩溃

`processPendingBatch`按租户稳定取到期且attempts<5的至多64键，不持行锁等待Redis。当前实现逐Pending键开启短RR读当前PG版本w和完整日活动计划，w<目标或缺源则记失败；w≥目标就直接按w重建，不要求中间版本事件全部到齐。

发布Redis后用读取时target条件删除，真实SQL为：

```sql
DELETE FROM unit_day_projection_pending
WHERE tenant_id = ? AND unit_id = ? AND utc_day = ? AND target_version = ?
```

|合成故障顺序|最后应保留什么|
|---|---|
|读目标103后，消费新目标105，再完成旧重建|DELETE target=103影响0行，105仍待办，不能误删新目标|
|Redis写成103后、删除Pending前崩溃|重做同版本同摘要幂等；随后删对应103目标|
|Inbox+Pending提交后Redis停机|ACK可成功；Pending保留、有限退避，读侧仍可权威回源|
|先收到105再收到103|GREATEST不降目标，按当前PG重建；旧片CAS不得覆盖新head|
|业务写事务回滚|占用/版本/Outbox全无新增，消费者不应收到一个已提交业务变化|

当前Redis返回PUBLISHED、IDEMPOTENT或STALE都进入“可条件清理”分支：STALE表示head已有更高版本，并非本次较旧片写成功。失败按1/2/4/8/16秒退避，条件匹配目标和旧attempts才递增；5次后保留诊断待办，更高目标可重启重试。需要可信驱动继续执行，不能把一张Pending表当成自己会运行的Worker。

例如开始时PG日版本102、Redis head102。甲预占事务提交后PG103、Outbox新增，Redis暂时102；乙的新RR期望103，因此不会把102当hit。Inbox随后提交Pending103并ACK，此时Redis仍可能102。PG重建/CAS成功后head103、Pending103删除，后续期望103的查询才热命中。任一中间窗口都不能拿“已经ACK”作为Redis已新鲜的证明。

## 12. 当前实现仍须保留的限制

以下为本轮源码静态核对，不是新跑的故障测试，也不在B职责内修代码：

- **局部时限不等于全请求截止。** Store每个future有网络等待限时，异常后跳过Redis约2秒；Retriever有500ms许可/跟随等待，但未贯通统一绝对deadline，循环最少1ms等待及批读/构建仍需计入总预算。PG重建按tenant批取unit集合×日期/最早至最晚范围，没有实现设计建议的每128精确键分批和完整limit+1物化探测。不能把“1024在途键、4并发”写成所有时间/内存都已硬限制。
- **同版坏data不一定自动修好。** Lua同版同摘要发现data已存在时只续TTL，不覆盖坏字节。decode会把普通损坏当miss，本次可由PG重建继续，但不能宣称同版损坏缓存已被写回修复。
- **摘要校验范围。** 当前batchGet检查二进制自身SHA及期望元数据，未额外比较解码SHA是否等于head中的SHA。它不是任意伪造Redis内容的完整验证方案，不把缓存当授权或业务写权威。
- **消息业务payload验证有限。** 通用Inbox验证公共信封；当前投影Effect没有逐项完整验证part/parts、重复日键、整数版本类型和事件目标不超PG当前版本等全部设计要求。Pending FK/正数约束不能替代这组语义；伪高目标可导致待办失败，不应被解释为合法占用变化。
- **退避并非覆盖所有抛错。** processPendingBatch对已分类的版本落后/缺失或Redis发布结果记录失败；PG查询、编码等直接抛出的异常可能退出当前批次，并非每键错误都已转为退避。待办仍在，需要上层驱动负责记录与后续重试，不能宣称任意异常都已自行恢复。
- **输入假设必须明确。** Retriever按SliceKey去重时保留第一项，没有拒绝同key不同期望版本；可信门面当前产生唯一版本清单，通用调用方不能随意传混版列表。leader重建的异常处理有宽泛catch，不应宣称所有程序错误都被准确分类。

这些限制不把既有真实测试改判为未发生，也不让未覆盖场景自动过关。投影管道、默认精确路径、最终交易验证各有职责；要投产或切流，仍须执行角色补足具体运行、范围和故障断言。

## 13. 已有实验与证据应怎样阅读

|证据|实际断言|能支持的结论|
|---|---|---|
|`UnitDayPlanCodecTest`|黄金位序、108/114格；10000组三粒度/大版本往返；坏字节/错版本拒绝|编解码与边界已测；随机往返预期也复用ExactAvailability，不能说所有差集辅助完全独立|
|`UnitDayRedisAndMqProjectionIT`|真实GETBIT、2^53附近Lua比较、同版冲突、Pipeline与Pending终态|真实中间件组件联动；早期消息测试手工造版本/append不能单独证明业务生产者|
|同类32并发冷读|future结果版本/摘要一致、map归零；当前源码允许PG重建≤2|原日志观测1次重建/31合并，不等于对任意调度保证严格只有1次|
|`MultiConstraintDualPathE2EIT` Group E|真实Hold推进日版本并发事件、旧token拒绝、不可路由返回PENDING、F热门面不扫描UNIT计划行、Redis故障走PG|比单独fetchSlices更接近业务；F实验仍不等于患者默认切流|
|D-M04-02追加回归|Redis投影IT显式传环境参数3/3、0跳过|不能继续把01B时的一个Redis跳过说成当前从未补验；仍不证明全性能矩阵|

[D03原记录](../../验证记录/D-M03-03-资源日位图投影与可靠回源.md)记录PG17.9、Redis7.4.2、RabbitMQ4.4.1的隔离环境，核心命令退出0、Codec3/3、三件套3/3。单日片冷热实验为热n=100、P50=1.519ms；冷n=30、P50=23.669ms，约15.58倍。它只表示单片hit与rebuild差别，**不是完整预约检索加速15.58倍**。完整检索还需要授权、配置、患者、实际、数量、候选和求解。

新验证见[D06](../../验证记录/D-M03-06-多约束组合预约与双求解路径验收.md)和[D-M04-02](../../验证记录/D-M04-02-组合预约取消与原子改约.md)。后者补了Redis专项不跳过，不能据此把方案中完整同负载C/D/F门面对照也标通过；本轮未见该完整R2结果就保留未核实。原日志、样本和命令在原记录，本章没有新增运行成绩或跨轮合计。

正确性比较应在同一声明快照、同一租户/患者/范围/精度下比完整域，不拿最新PG和旧声明快照直接比。性能必须包含冷构建、事件维护、网络和回源失败分母；先证明等价，再谈热点收益，不能用单片benchmark替代整单业务测量。

## 14. 怎样修改与验证这条链

新增一种改变active allocation的业务时，先检查受影响UNIT/UTC日键是否与真实占用一致，再确认同事务推进版本和写事件；失败回滚应逐表核对。只在查询层加一个失效调用无法保证业务提交与缓存意图原子一致。

更改片格式需增加版本并验证旧格式拒绝/兼容策略；更改Δ会改变Key与编码N，不能复用旧data。缓存患者或实际使用是新的共享与版本问题，不可仅往现有Key多加一个字段就宣称沿用本章证明。

可手算复验：PG当前105、第一次读取期望103、Redis head105。这个片即使“更新”也不能填进旧快照；应按原期望重建，若PG已不再103则整单重读。再将消费目标105插入到旧重建删除前，旧DELETE target103必须保留105。练习只是教学推演，本文不把它算作实际集成测试。

本章自检覆盖业务、表结构、调用链、精确编码、竞争/崩溃终态和证据边界，无外部Chat试讲。主要源码为domain/availability下`UnitDayPlanCodec`，infrastructure/availability下`UnitDayRedisProjectionStore`、`UnitDayProjectionRetriever`、`UnitDayProjectionPipeline`、`OrderCandidateFacade`，以及outbox/inbox与booking实际生产者。后续第五章进入多约束候选生成与DAG传播，缓存只能提供输入，不能替调度器删任务或放宽硬约束。
