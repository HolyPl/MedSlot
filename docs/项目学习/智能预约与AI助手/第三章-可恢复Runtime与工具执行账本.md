# 第三章：可恢复Runtime与工具执行账本

患者已经看到“把截止从10:00调整到10:10”的建议，但还没回答，服务进程重启了。系统需要继续记住原条件、待确认的精确变化和已经消耗的计算预算；它还必须知道，之前那一步到底完成了没有。

本章属于模块8第二主题，覆盖F13的会话、Run、持久等待、恢复、暂停/取消和预算，以及F14结构化工作状态，核心为C4服务C5。先读[第一章](第一章-从患者原话到可信ConstraintIR.md)和[第二章](第二章-真实求解冲突诊断与What-if协商.md)可以理解IR及What-if；这里会复习必要边界，使这篇也能独立说明一次恢复过程。

事实依据为当前Java Runtime、Worker、MQ实现、V53及后续迁移、D08-02 r2/03/05/06整改和INT-05记录。本章聚焦**只读协商Runtime**。正式交易的未知结果必须查业务回执，留给第五、六章深入讲；不能把这里“允许重复计算”套用成“允许重复预约”。本轮只写文档，没有重跑任何真实依赖测试。

## 1. 服务退出后，丢掉的可能不只是聊天记录

接着使用合成患者两检查、甲设备、10:00截止的案例。前章已解释：当前条件不可行，Java给出只改截止到10:10的已验证反事实。现在至少有四种不同中断：

1. 请求已经收到，客户端没收到响应，又发一次。
2. Java登记了求解意图，尚未求解就崩溃。
3. 求解结果已在内存中，写结果前进程退出。
4. 数据库已提交结果，响应丢失。

如果只在Java Map保存状态，重启后不知道条件和执行位置；如果只存一个摘要，也无法反推出原条件；如果只听MQ，消息丢唤醒或Broker离线就可能永久不再执行；如果只做租约却不检查旧代次，旧Worker醒来还可能覆盖新结果。

当前方案让Java在PG中管理结构化协商状态及执行资格。Python提取器没有数据库凭证，不保存完整患者原话来恢复，也不能签发自己继续执行的权限。恢复所需的是经过验证的IR、对象绑定、待处理操作、待决变化和结果引用，不是把历史提示词再发一遍。

“可恢复”具体指从已提交合法状态继续，允许受限的只读重算，拒绝旧代次写入；它不保证每次计算只执行一次，不保证任意故障永远自动成功，也不等于正式预约成功。

## 2. 先区分会话、Run与Job

### 2.1 三个对象解决三个问题

- **Agent Session**：把同一患者的协商归属隔离起来，保存tenant/principal/patient关系；不是登录会话本身。
- **Agent Run**：一次特定订单协商的业务进度。它知道正在计算、等待用户、暂停，还是已经得到试算终态。
- **Agent Run Job**：此刻由谁执行这份Run、什么时候可领取、租约到哪、已经尝试几次。每个Run有一行Job，MQ不直接拥有执行资格。

只读Run即使到了TRIAL_READY，也没有产生预约。后续正式执行另有Run用途和授权状态，不把原只读终态重新打开。

### 2.2 双状态为什么不能合并

|Run.phase|常见Job.state|业务解释|
|---|---|---|
|RUNNING|READY|有工作可推进，等待领取|
|RUNNING或WAITING_TOOL|LEASED|某Worker获得有限期执行资格；WAITING_TOOL表示工具意图已登记|
|WAITING_USER|PARKED|等患者决定/补充，释放Worker和连接|
|SUSPENDED|PARKED|人为暂停，记录resume_from_phase|
|TRIAL_READY|DONE|已验证只读建议就绪，未预占/预约|
|PROVEN_INFEASIBLE / UNKNOWN等终态|DONE|当前域的不可行结论或无法确定；范围仍看结果|
|FAILED|DEAD或DONE|重试耗尽常为DEAD，永久拒绝可直接结束；不是资源释放证明|

Phase枚举还包含CREATED、VERIFYING等领域状态；当前持久启动直接写RUNNING，不能画成每次都一定落库CREATED→VERIFYING。AgentRunStateMachine提供纯领域归约模型，Runtime持久方法也直接校验/写转换；不能宣称所有SQL路径都调用同一个reduce方法。

TRIAL_READY、PROVEN_INFEASIBLE、UNKNOWN、STOP_NO_PROGRESS、BUDGET_EXCEEDED、CANCELLED、FAILED在当前Phase模型中是不可逆终态。PAUSE/RESUME只作用于允许的非终态。取消只读Run终止后续协商；没有正式Hold可供它释放，更不代表取消某个已确认预约。

```mermaid
flowchart LR
    A[RUNNING + READY] --> B[领取：LEASED]
    B --> C[T1：WAITING_TOOL + INTENT]
    C --> D[事务外计算]
    D --> E[T2：TRIAL_READY + DONE]
    D --> F[T2：WAITING_USER + PARKED]
    F -->|合法接受或补充| A
    B -->|租约到期后新代次接管| B
    F -->|等待过期| G[UNKNOWN + DONE]
```

此图只画只读主线，不包含所有拒绝、暂停和重试分支，也不画正式预约交易。

## 3. 真实数据库如何保存一份可恢复状态

V53建立七表；V54增加Run用途等执行配套，V55增加auth_session.session_ref，V57为只读Run增加origin_auth_session_ref。表名相似但职责不同：

|表|关键字段及实际类型|业务理由|
|---|---|---|
|agent_session|tenant_id/id/principal_id/patient_id uuid|会话归属与同租户引用|
|agent_run|id/session_id/order_id等uuid；order_revision/run_version/head_seq/checkpoint_seq bigint；phase varchar(32)；budget/pending_decision jsonb；waiting_expires_at timestamptz|当前业务头、版本、预算、等待期限|
|agent_session_start_receipt|session_id/run_id uuid；command_id varchar(128)；request_digest varchar(64)|启动请求去重，避免重试产生第二个Run|
|agent_run_job|state varchar(16)；owner varchar(128)可空；fence bigint；attempt integer；due_at/lease_until timestamptz，后者可空|调度资格及重试，与业务状态分开|
|agent_run_event|run_id uuid；seq bigint；kind varchar(40)；command_id/request_digest可空；redacted_payload jsonb|有序且脱敏的已提交事件|
|agent_checkpoint|seq bigint；schema_version integer；previous_digest/state_digest varchar(64)；state jsonb|完整结构化恢复点及链|
|agent_tool_execution|action_id varchar(128)；operation_key/input_digest/context_digest/result_digest varchar(64)；ir_version/fence bigint；status varchar(24)；attempt integer；result_payload jsonb|一次逻辑工具动作的意图、尝试与可信结果|

这些表使用同租户复合键/外键。Agent Session的id与auth_session.session_ref不同：前者是产品会话，后者是非秘密的原登录引用，不能混用。

Job的关键**真实DDL节选**：

```sql
PRIMARY KEY (tenant_id, run_id),
FOREIGN KEY (tenant_id, run_id) REFERENCES agent_run(tenant_id, id),
CHECK ((state = 'LEASED') = (owner IS NOT NULL AND lease_until IS NOT NULL))
```

它使一份Run只有一行执行资格，LEASED必须有owner和lease_until；其他状态不能残留这些字段。但数据库CHECK不会替应用判断租约当前是否过期，仍须在权威提交时比较时间。

READY和LEASED各有条件索引，分别支持到期任务发现和过期租约扫描。Checkpoint的同租户/run/seq外键关联同序事件；事件非空command_id有唯一索引；账本有UNIQUE(tenant_id, operation_key)。这些分别保护不同重复，不是一个“全局幂等键”包办全部。

### 3.1 为什么同时有当前头、事件和Checkpoint

Run头便于判断阶段和版本；事件说明刚才发生了什么；Checkpoint保存接下来怎样继续。只存事件摘要却没有IR，就算知道“改过截止”，也不知道当前其他硬条件是什么。

Checkpoint.state实际包含：

```text
phase / resumeFrom
constraintSet：完整IR及历史结构
boundObjects：订单、条目、设备/人员别名到真实对象的Java侧绑定
factsDigest / lastAttemptSig / budget
turnNumber / logicalStep
pendingOps / pendingClarifications / pendingUnsupported
pendingDecision / rejectedDecisionDigests
witnesses / lastToolRef
完成特定结果时另存primaryOperationKey / primaryResultDigest / 查询窗口 / 分支
```

这是结构示意，不是可直接复制的真实JSON行。UUID绑定仅Java侧保存，不发给Python；原话在提取后最小化为摘要、码点数和结构化提议，不能把state误称完整患者聊天转录。

event和checkpoint有拒绝UPDATE/DELETE的触发器，应用按seq追加；Run头更新指向新检查点。触发器与摘要链防普通错误覆盖，但不是拥有数据库超级权限者无法篡改的外部公证。

## 4. 启动、领取与原登录：资格从哪里来

### 4.1 START重试先查回执

正式startRunHttp调用Runtime，先验证本人及原登录，再查(session, commandId)启动回执。同载荷返回原Run，异载荷409。已有回执的顺序重试在调用Python前返回，避免重复提取。

首次启动则在写事务外调用Python最小化提取，随后一个PG事务中：

1. 创建/锁定本人Agent Session，二次检查回执，序列化并发提交。
2. 核对订单归属及修订。
3. 新建RUNNING Run、START事件、seq=1 Checkpoint、READY Job及启动回执。
4. 同事务追加AgentRunReady Outbox。

因此成功提交不会只留下回执而没有Run，失败则整组回滚。同键并发可能在提交前分别做过事务外提取，不能据回执存在宣称所有竞态下Python恰执行一次；保证的是一个有效已提交Run。当前开关路由及真实HTTP输入约束见前章，不重复生成接口清单。

### 4.2 Worker怎样领取

在线claimBatchOnline限定run_kind='READ_ONLY'且origin_auth_session_ref非空，历史隔离Run和正式执行Run不能误领。查询找READY且due_at已到，或LEASED但lease_until已过期的Job，使用FOR UPDATE OF j SKIP LOCKED。

SKIP LOCKED让并发Worker跳过已被别的事务锁住的Job，不意味着跳过业务约束。选中后在短事务内更新owner、lease_until，fence和attempt递增。以下是领取UPDATE的**真实节选**：

```sql
UPDATE agent_run_job
SET state = 'LEASED', owner = ?, fence = fence + 1, attempt = attempt + 1,
    lease_until = ?, updated_at = ?
WHERE tenant_id = ? AND run_id = ?
  AND ((state = 'READY' AND due_at <= ?) OR (state = 'LEASED' AND lease_until <= ?))
```

实际后面还有READ_ONLY/原登录存在条件及RETURNING fence, attempt；这个节选用于说明领取竞争，不能单独代替完整SQL。

Worker在claim前先用Semaphore预占实例并发许可，避免领走超出线程容量的租约。当前maxConcurrent被限制在1～8，机构活动数还参与领取筛选；这是实例内有界控制，不能称多实例全局硬并发上限。执行期间定时renewLease，执行结束归还许可。续租失败不让旧结果获得写权限，最终仍靠T2裁决。

### 4.3 原登录引用不等于后台代持Token

Worker通过LeasedReadOnlyRef(tenantId, runId, workerOwner, fence)进入IdentityService。后者自持短RR READ ONLY连接，验证Job租约、Run用途、原auth_session.session_ref有效、账号/机构/角色及订单归属，绝不查询token_hash，也不制造通用Actor。

V57对已绑定origin_auth_session_ref设置不可换绑保护，且不建立阻碍会话清理的外键。原登录登出、过期、账号停用等会使后续执行拒绝；同患者重新登录也不是原Run的当然续谈凭证。

早期08-02隔离测试曾用新登录Actor续谈；正式HTTP后续已严格绑定原登录。教材应保留旧测试的历史证明范围，不能把“重启后可恢复”解释成“任意新登录都能继续旧Run”。进程重启与用户登录失效是两件事。

## 5. 一步执行的核心：T1 → 事务外计算 → T2

这是本章最重要的调用链：

```text
Worker领取并获得owner/fence
 → executeClaimedJobByOriginSession
 → 加载合法只读上下文与当前事实摘要
 → T1短事务：核资格/Checkpoint/对象绑定 → 账本检查 → INTENT + 预算预扣
 → 结束T1，释放写锁
 → ReadOnlyNegotiationService执行真实查询/求解/独立验证
 → T2短事务：再验身份、业务版本与最终租约 → 提交结果/事件/Checkpoint/Job
```

### 5.1 T1：先留下意图，再允许计算

T1按适用身份锁→Job→Run→工具账本顺序核验。当前来源会话验证会对auth_session/principal/tenant使用FOR SHARE；Job及Run再加行锁，不能一边持Run一边反抢Job。

T1恢复完整IR，核对对象别名绑定，应用待处理操作；缺权限、过期租约、终态/暂停、陈旧绑定或损坏Checkpoint都不能继续。要请求澄清的输入可直接PARKED，不硬跑求解器。

工具键为RO_V2规范编码摘要：

\[
K=H(\text{RO\_V2}, tenantId, runId, turnNumber, logicalStep, branchId)
\]

本章H仅表示应用使用的标准摘要函数，不讨论密码分析。K识别一次逻辑动作；input_digest另绑定IR、对象绑定、包络与策略；context_digest保存权威事实摘要。operationKey不直接放入factsDigest，因而同一个动作重试可以先判断旧结果是否仍适用。

没有可复用结果时，T1写INTENT账本，预扣本次solve，追加TOOL_INTENT事件和Checkpoint，Run推进WAITING_TOOL。预算预扣的**真实节选**：

```java
RunBudget reservedBudget = budget.reserveSolve(routingMode == RoutingMode.FORCE_CPSAT, false)
    .withNoProgress(nextNoProg);
long nextSeq = curSeq + 1;
```

这些写入在同一事务内完成。不是先调用工具、成功后才扣预算；否则反复崩溃就可以无限“免费”求解。

### 5.2 事务外：连接和锁不陪着算法等待

T1提交后才调用第二章的ReadOnlyNegotiationService，后者自己用短RR快照取事实，再在内存中求解和验证，不在T1写事务中做CPU搜索或等Python/CP-SAT。

额外评估通过PreSolveBudgetGate在受owner/fence/lease保护的短事务中预扣，再执行。这保证额外solve不能绕过总求解次数；墙钟剩余不足则停止，不借500ms保底恢复预算。

内存结果还没过T2就不能对用户宣布有效提交。真正的业务预约更不能由它产生，本章所有工具都是evaluate_read_only。

### 5.3 T2：为什么检查一次租约不够

假设T2进入时租约尚有效，随后等待数据库行锁，拿到锁时已经过期。如果只在方法入口取一次时间，旧Worker仍可能提交。

当前T2先重验身份，锁Job和Run，核对阶段及T1预期Run版本；准备工具结果、事件和Checkpoint后，在事务末端用数据库clock_timestamp重新裁决。**真实SQL及回滚节选**：

```java
int fenceOk = jdbc.update("""
    UPDATE agent_run_job
    SET state = ?, owner = NULL, lease_until = NULL, updated_at = ?
    WHERE tenant_id = ? AND run_id = ? AND state = 'LEASED'
      AND owner = ? AND fence = ? AND lease_until > clock_timestamp()
    """, nextJobState, nowOdt, job.tenantId(), job.runId(), job.owner(), job.fence());
if (fenceOk != 1) {
    status.setRollbackOnly();
    return new StepOutcome(false, "FENCE_LOST_AT_T2", curPhase, curSeq, job.fence(), false);
}
```

owner识别执行者，fence区分同一Job的不同代次，lease_until限制当前代次的时间资格，三者共同成立。最后UPDATE失败时，此前同事务内对账本、Run头、事件、Checkpoint的修改全部回滚，不能留下“Job未完成但结果已发布”的半状态。外层拿到COMMITTED后才算本步结果已提交。

若身份验证失败，当前代码另经受栅栏保护的永久失败收口推进FAILED和终止事件，而不是只返回一段错误、让任务永久到期重领。登出与T2的竞争由共享身份锁和登出写锁串行：谁先取得有效提交顺序，另一方按最新状态处理。

## 6. 工具账本：不能捡最新一行当答案

### 6.1 INTENT、VERIFIED与STALE各是什么意思

|账本状态/情况|恢复处理|
|---|---|
|不存在K|登记INTENT、预算预扣后计算|
|INTENT且input一致|上一尝试未完成可信提交，受限重算；attempt递增|
|同K但input_digest不同|TOOL_OPERATION_KEY_INPUT_CONFLICT，拒绝混用动作|
|VERIFIED且结果摘要正确、事实一致|可以复用，不再扣一次solve|
|VERIFIED但结果摘要不符|TOOL_LEDGER_CORRUPTED，不能用重算掩盖损坏|
|VERIFIED且事实变化|旧行标STALE，logicalStep递增，新K登记新的尝试|
|UNKNOWN|没有成功证据，不能解释成已证无解或永久负缓存|

VERIFIED说明工具结果经过当前可信处理，并不一概表示“可预约”：结果也可能是已证不可行。必须再看evalStatus及见证。result_payload中的trialOnlyNotice始终提示未预占、未预约。

当前复用会**先重算结果摘要，再判断context_digest**。若先比较事实不匹配就重算，会把账本被损坏的问题悄悄掩盖成普通过期。

原VERIFIED行发生事实漂移时，下面是**真实连续节选**：

```java
jdbc.update("""
    UPDATE agent_tool_execution SET status = 'STALE', updated_at = ?
    WHERE tenant_id = ? AND operation_key = ?
    """, nowOdt, job.tenantId(), opKey);
logicalStep = logicalStep + 1;
actionId = AgentRunStateMachine.canonicalActionId(job.runId(), ckpt.turnNumber(), logicalStep, "primary");
opKey = AgentRunStateMachine.computeOperationKeyV2(job.tenantId(), job.runId(), ckpt.turnNumber(), logicalStep, "primary");
insertNewRow = true;
```

账本仍会按协议更新status/attempt/result等，**不是追加只写表**；append-only的是事件和Checkpoint。保留旧K并创建新K保护的是历史已验结果的归属，不是说所有列永远不变。

### 6.2 为什么不使用ORDER BY created_at DESC LIMIT 1

一个Run可能包含原条件求解、反事实、重试和新一轮；“最后写入的工具结果”可能不是最终展示方案的依据。当前TRIAL_READY检查点明确保存primaryOperationKey及primaryResultDigest。交给后续正式执行前，verifyTrialReadySourceInTx按这个精确K查VERIFIED账本，再比较结果摘要、IR、事实及非空见证。

精确查询的**真实节选**：

```sql
SELECT status, result_digest, result_payload::text AS payload_json, context_digest
FROM agent_tool_execution
WHERE tenant_id = ? AND run_id = ? AND operation_key = ? AND tool_name = 'evaluate_read_only' AND status = 'VERIFIED'
```

它仍不是交易授权：这一步只证明候选来源可信。第五章再讲真实AGENT Plan、预占与确认授权及operation_receipt。工具账本、授权动作和正式业务回执三者不能互换。

## 7. Checkpoint怎样恢复原条件，而非猜测聊天内容

### 7.1 四种摘要的职责

|编码域|保护对象|当前边界|
|---|---|---|
|RO_V2|一个Run/轮次/逻辑步骤/分支的操作身份|不代表正式交易幂等键|
|CKPT_V2|可信主体/会话/Run、seq、前摘要、事件摘要和完整规范化state|防链断裂/错误关联；不是签名或独立身份凭证|
|DECIDE_V2|具体条件变化、原版本、上下文、到期及展示摘要等|只确认条件修改，不授权预约|
|FACTS_V3|当前权威配置/占用/实际使用/余额及版本向量|不是资源锁；FACTS_V2旧格式不能直接用于当前VALID展示|

不要因为Run状态机文件还保留CKPT_V1方法，就把它当当前恢复格式。早期V1缺完整IR；现在加载器明确拒绝LEGACY_CHECKPOINT_V1_UNSUPPORTED和未知Schema，不能恢复为空IR再偷偷放宽条件。

### 7.2 从创世点校验到当前头

加载器按每页64条，从seq=1读到Run指定头：

1. 要求序号连续，每个Checkpoint有同序事件。
2. previous_digest必须等于上一条已验摘要；第一条从GENESIS_DIGEST开始。
3. state与事件载荷规范化，再算CKPT_V2，与state_digest比较。
4. 检查大小上限256KiB，不接收未知Schema。
5. 确认最后序号为expectedHeadSeq、头phase与Run投影一致，再decode完整IR和待决等状态。

**真实连续节选**：

```java
String recomputed = AgentRunStateMachine.computeCheckpointDigestV2(
    key, seq, prevDig, evtDigest, canonicalState);
if (!recomputed.equals(storedDigest)) {
    throw new RuntimeExceptionEx(409, "CHECKPOINT_CORRUPTED",
        "CKPT_V2 digest mismatch at seq=" + seq + " (tampered or corrupted)");
}
```

只查最新JSON行无法发现中间缺项、错事件或前链被替换。只保存hash又不能恢复条件。当前完整重放的成本随历史序号线性增长，分页只限制单次取回量，不让总校验变为O(1)；历史有界、检查点大小及Run预算共同控制开销，没有实现任意长会话的通用快照压缩平台。

### 7.3 恢复后仍要读当前权威事实

Checkpoint恢复的是“当时知道什么”，不是“现在仍有权且资源仍空”。Worker重新核原登录、订单/绑定和FACTS_V3；事实漂移触发重新评估或STALE展示，不沿用旧见证成交。

尤其不能恢复旧Python全局变量或从自然语言摘要“猜回”设备硬要求。08-02 r2的真实红测发现旧实现只存摘要、原话泄漏、事实变化未改context；修正为完整结构化状态及最小化输入后才有跨进程恢复证据。

## 8. MQ唤醒与PG扫描怎样配合

### 8.1 消息通知“有任务”，数据库决定“能不能做”

READY状态与AgentRunReady Outbox同事务提交。AgentRunMqPipeline按本事件类型领取Outbox，publisher confirm配mandatory发送到持久direct交换机和队列，routingKey为agent.run.ready.v1。真实名称含部署前缀，不把测试前缀当永久生产拓扑。

消费端在PG事务插入inbox_event，以tenant/consumer/event去重，检查READ_ONLY、原登录存在、READY、due_at已到及scheduleSeq匹配head_seq。事务提交后才ACK；提交后ACK丢失，重投由Inbox去重。

重要的是，这个消费者不是直接执行算法，也不随意把PARKED改READY。它返回是否存在有效唤醒，由Worker调度扫描/领取。旧消息不能提前due_at，不能取消退避，不能重开暂停或终态。原登录有效性仍在正式读取与提交时重验。

### 8.2 没有MQ为什么还可以继续

PG扫描发现READY或过期LEASED，沿同一个claim协议推进。MQ离线只是失去快速提示，不丢失数据库任务事实。反过来，PG轮询间隔不等于业务完成时延，仍取决于线程许可、租期、预算、算法和数据库健康。

等待用户由waiting_expires_at单独管理，Job PARKED不轮询调用模型。超期扫描先发现，再按Job→Run锁序重验，避免与DECIDE反向加锁。决定与过期只应有一个有效转换；失败方读取新状态或得到冲突，不把过期等待无限续命。

瞬态失败最多3次尝试，当前按attempt走1s、2s退避，耗尽转FAILED/DEAD；到期重领也会增加Job attempt，它不是纯“网络错误计数”。失败记录需要当前有效fence。授权/协议永久错误、损坏Checkpoint、预算停止不能套同一无限重试。没有Redis执行锁，也没有实现额外通用工作流平台。

## 9. 用三条时间线检查恢复正确性

下面均为**合成记录视图**，owner/fence/seq用小数便于手算，不冒充测试原始ID。省略未变化字段，但明确最终状态和不变项。

### 9.1 T1已提交，进程立即退出

|时刻|Run与Checkpoint|Job|工具账本/预算|
|---|---|---|---|
|启动|RUNNING，head=1|READY，fence=1，attempt=0|无账本；solvesUsed=0|
|A领取|头暂不变化|LEASED，owner=A，fence=2，attempt=1|无新结果|
|A提交T1|WAITING_TOOL，head=2，保存完整IR|仍A/fence=2|K1=INTENT；solvesUsed=1|
|A退出|已提交头不丢|租约到期前仍LEASED|没有VERIFIED结果|
|B到期接管|恢复head=2及IR|owner=B，fence=3，attempt=2|同K1输入一致，重新预扣后solvesUsed=2|
|B完成T2|新头/Checkpoint，假定TRIAL_READY|DONE，owner/lease清空|K1结果可信提交，solvesUsed不退回|

中间会追加新的TOOL_INTENT等序号，不要求B的T2紧接seq=3。重要的是已提交预算不因重启清零，旧Worker不能提交。只读重算两次是允许的；正式预约、分配、余额、Plan仍没有因这些步骤新增。

### 9.2 A算得慢，B接管后A复活

A持fence=7，租约到期；B领取变fence=8。A算完准备T2时可能仍有一份合法见证，但执行资格已经丢失。末端UPDATE要求owner=A、fence=7及有效lease，匹配不到一行，整笔T2回滚。

最终只有B能提交有效下一头；A的内存结果不能更新账本、事件、Checkpoint或唤醒等待。若A尚未进入数据库，B直接接管；若A已持行锁却跨过租约到期，末端数据库时钟检查同样阻断，不能用早先采的now糊弄过去。

这说明Lease给“临时执行权”，fence给“代次裁决”，行锁给“同一时刻写入顺序”；三者职责不同，任意一个都不能单独代替另外两个。

### 9.3 T2已提交但响应丢失；或患者正在等待

T2提交后，账本、STEP_COMMIT事件、Checkpoint和DONE/PARKED Job已一起生效。客户端GET读回当前头即可，不需要因为网络没回就把计算从头再跑，更不能创建另一预约。

若当前WAITING_USER/PARKED，服务退出后数据库保留准确pendingDecision。重启后原有效登录可读出精确变化；拒绝只增Run进度，IR不变；接受只改指定条件，READY后重新查询求解。若期间资源改变，旧见证不保证可用。没有持续睡眠的Java线程或持有一整个等待期的数据库连接。

这条恢复只对仍满足当前原登录等门禁成立。原登录已登出，应拒绝并按合法流程重新开始，而不是后台保存患者秘密Token继续执行。

## 10. 预算、无进展与当前保证的边界

RunBudget当前默认最多6轮、12次solve、2次CP-SAT计数、3次What-if计数、24帧、8000ms墙钟计量及2次无进展上限。前章单次诊断的8次/3次/8s是另一层局部预算；不能把它们当同一计数器。

默认solve从8调到12有真实原因：一次4约束诊断可能耗完8次，用户接受10:10后没有预算重新试算。05 r2记录了失败与调整，不能为了教材整齐把它写成最初就设计完美。

尝试签名绑定factsDigest、irDigest、分支和操作，不含随机requestId；相同输入重复且没有进展才累计STOP_NO_PROGRESS。新消息ID或重新领取不会神奇地变成新语义进展。合法新轮不重置整个Run预算。

同时要诚实说明当前代码的计量范围：

- solve次数在T1/额外评估前持久预扣，已提交次数不因崩溃退还；重算可能再次收费一次计算次数。
- 墙钟消耗主要在T2用elapsedMs追加；本轮不能据此保证进程在T2前崩溃时，每一毫秒都已经永久记账，更不能承诺绝对8秒响应。
- 服务层额外评估的PreSolveBudgetGate当前传入isWhatIf=false，自动路由CP还存在T2补计逻辑；因此不声称所有What-if/自动CP分支都已按类别逐次预扣。局部诊断仍有自身限制，需进一步核对持久分类统计。
- 领域状态机/预算单测与Runtime SQL实施不是同一个执行入口；应以真实持久/故障测试确认适用不变量，不能只凭一个纯函数测试推出整条链正确。
- Worker包络目前从固定Asia/Shanghai当地零时构造并加searchHorizonDays天；不能据机构ZoneId机制就宣称在线Worker已覆盖任意机构时区/DST包络。核心RR仍按实际输入范围计算。

这些是本次静态核对的实现边界及待后续执行者确认项，未做新故障复现、未修改业务或调整验收。保留边界不阻塞下一篇可信展示/SSE与偏好教材，但不把完整预算或任意时区支持虚标为已验。

## 11. 哪些恢复结论已有真实证据

本节是核对已有测试及原记录，**不是本轮重新执行**。

|风险|真实测试如何构造与断言|可以得出的结论|
|---|---|---|
|把new对象当重启|08-02 r1只有同JVM换Runtime；r2子JVM用halt(99)，父进程检查退出码并用新PID接管|只有后续证据支持真实进程崩溃恢复，不能重写r1历史|
|T1后/求解后崩溃|RecoverableAgent02R2CrossProcessE2EIT的W04/W05各10次，子JVM真实退出|新代次接管，已预扣solve不退，正式业务零新增|
|丢ACK/断Broker|W01使用已关闭通道真实发布失败；W03使用不可达端口；Inbox提交后重复100次|去重和PG补偿可推进；不证明业务exactly-once|
|旧Worker与锁跨租期|W08旧Worker晚回，W09用pg_blocking_pids观测真实行锁跨租期|每类10次，最终整改记录旧写0；不是只sleep后猜锁等待|
|暂停/取消/到期竞争|W10/11/12双向屏障控制，双方各5次获胜|只允许一个合法转换，Job→Run锁序受测；终态不回退|
|纯MQ或纯PG驱动|AgentReadOnlyStream05R2E2EIT关闭其他触发方式，MQ自动10轮；断专属MQ后PG10轮|区分10轮MQ成功与10轮PG补偿，没有拿人工claim冒充自动Worker|
|登出与T2竞争|AgentM0806PhaseAE2EIT真实身份行锁，pgBlockingObserved=6，logoutWins=3/t2Wins=3|验证共享身份锁裁决顺序；已提交结果不被后来登出假装撤销|
|账本/Checkpoint损坏|红测复现缺IR、原文泄漏、事实漂移；后续篡改结果摘要/检查点|拒绝损坏，不用重算掩盖；原始失败与修复分开|
|正式应用重启|INT-05正式JAR真实PID变化，原登录与协商隔离及交易回执恢复分组验证|正式整服链与专项子JVM故障是不同证据，不能混算|

D08-03补强后的R4记录是12个具名窗口各10次、合计120次，并动态统计，不能用早期“四大类合计10次”的口径代替。特定机器上的P50/P95包括租约等待及进程启动等条件，本章不把它们写成普遍恢复SLA。

历史回归也需按最终勘误：08-02 r2宽回归实际36 run、1 failure、2 skipped，实际通过33；后续旧断言窄复验4/4通过，不能合成一次全绿。05 r2 infra曾有1个既有groupE错误，06阶段A才修复并补全量复验。教材不删除失败、不拼接测试计数。

前章引用的40场景17/23、21/23是中途口径；08-02 r2后续已统一评分：sameTargetDenom=16，singleVerified=14/16、mergedSingleVerified=16/16、multiVerified=14/16，待确认和变更需求等分列。它证明确定性评测口径，不能拿来宣传多轮必然提高成功率，更不是真实大模型R5结论。

若修改恢复代码，优先检查：T1提交后退出的新尝试是否保留IR/预算；旧fence的T2是否回滚全部表；账本损坏与事实漂移是否分开处理；PARKED是否真的不被MQ重新唤醒；原登录撤销是否在读与提交两侧都有门禁。

领域状态机测试入口示例（仓库根，**本轮NOT RUN**）：

```powershell
./backend/mvnw.cmd -B -ntp -f backend/pom.xml -pl medslot-domain "-Dtest=AgentRunStateMachineTest" test
```

真实PG/MQ/跨进程与Linux测试按相应原验证记录的隔离环境、开关和命令执行；纯状态机单测不能代替它们。本轮只核对文档链接、连续源码/DDL节选及独立状态/代次数例，不调用模型、不测性能、不宣称外部AI已试讲。

## 12. 下一步：恢复出来的内容，怎样可信地给患者看

有了当前头、精确账本绑定与权威事实重验，系统仍要处理SSE断线、事件游标、历史结果过时、较大快照和已撤销长期偏好。第四章将讲可信展示、SSE恢复与长期偏好；不会让浏览器仅凭一条旧“试算成功”事件跳过当前有效性检查。

继续学习时可以用三个追问检验理解：为何数据库已提交而响应丢失时应查状态？为何lease有效但fence旧仍不能提交？为何只保存哈希不足以恢复用户条件？答案都应落在本章的数据和事务步骤，而不是一句“用了MQ就可靠”。

## 溯源

- [模块8取材指南](../../项目设计/模块8智能预约教学阅读指南.md)、[可恢复会话设计](../../项目设计/智能预约可恢复会话与只读工具账本.md)、[D08-02及r2/后续勘误](../../验证记录/D-M08-02-智能预约可恢复会话与只读工具账本.md)、[D08-03补强证据](../../验证记录/D-M08-03-智能预约本人新单授权与回执恢复.md)、[05及06整改](../../验证记录/D-M08-05-本人只读协商会话与可恢复事件流.md)、[INT-05](../../验证记录/系统联调-D-INT-05.md)。
- [Runtime](../../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/agent/RecoverableAgentRuntimeService.java)、[Worker](../../../backend/medslot-server/src/main/java/com/medslot/server/agent/AgentReadOnlyWorker.java)、[MQ Pipeline](../../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/agent/AgentRunMqPipeline.java)、[IdentityService](../../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/identity/IdentityService.java)、[领域状态机](../../../backend/medslot-domain/src/main/java/com/medslot/domain/agent/AgentRunStateMachine.java)。
- [V53](../../../backend/medslot-infrastructure/src/main/resources/db/migration/V53__agent_recoverable_session_and_ledger.sql)、[V55](../../../backend/medslot-infrastructure/src/main/resources/db/migration/V55__agent_booking_r2_auth_session_and_integrity.sql)、[V57](../../../backend/medslot-infrastructure/src/main/resources/db/migration/V57__agent_ro_run_origin_session_and_display.sql)。
- [真实子JVM测试](../../../backend/medslot-server/src/test/java/com/medslot/server/agent/RecoverableAgent02R2CrossProcessE2EIT.java)、[子进程故障入口](../../../backend/medslot-server/src/test/java/com/medslot/server/agent/AgentTestWorkerMain.java)、[自动MQ/PG测试](../../../backend/medslot-server/src/test/java/com/medslot/server/agent/AgentReadOnlyStream05R2E2EIT.java)、[登出/T2竞争](../../../backend/medslot-server/src/test/java/com/medslot/server/agent/AgentM0806PhaseAE2EIT.java)。


后续正文：[第四章：可信展示、SSE恢复与长期偏好](第四章-可信展示SSE恢复与长期偏好.md)。
