# 第四章：可信展示、SSE恢复与长期偏好

患者看到“试算方案就绪”后，页面断网了；重新打开时，另一个患者已经占用了原时段。与此同时，患者刚撤销“优先下午”的长期偏好，旧页面却还保留下午优先的排序。系统怎样避免把旧进度、旧候选和旧偏好拼成一个看似可信的预约建议？

本章沿这条业务解释模块8的可信展示、Agent运行进度SSE及非临床时段偏好，对应F13可观察与隔离、F14-05～08、F16-12和必要F18保护，核心C4服务C5。建议结合[第三章](第三章-可恢复Runtime与工具执行账本.md)理解已提交事件与Checkpoint；本章也给出必要结构，不要求自行访问数据库补齐关键机制。

事实依据为当前Runtime、AgentEventStreamModel、AgentRunSseStreamer、PatientTimePreferenceService、排序器、V59及05/06/07/08和INT-05最终证据。本章正式路由依赖identity profile及medslot.agent.ro-stream.enabled，开关默认关闭；启用仍须服务端认证和本人范围检查。**本轮只编写教材及静态核对，没有重新运行真实后端测试。** HTTP字段以生成OpenAPI为准，不另维护逐端点接口手册。

## 1. 页面要回答三个不同的问题

“Run到哪一步”“上次计算的候选现在还能不能用”“患者希望怎样看候选”是三个问题：

|信息|来源|变化时机|
|---|---|---|
|业务进度：RUNNING、WAITING_USER、TRIAL_READY等|PG已提交Run/Event/Checkpoint|工具、决定和控制命令提交后|
|当前结果有效性|完整Checkpoint/精确账本及当前权威事实检查|每次完整可信读取重新判断|
|非临床长期时段偏好|patient_booking_preference当前行|患者显式保存、修改、撤销或删除|

一个Run可以仍是TRIAL_READY，但候选已经STALE；一个Run的headSeq没有变化，偏好版本却已经从1变成2。不能只用一个“成功”标志或一串事件号代表所有状态。

前几章说明：TRIAL_READY只表示已得出可信试算，HELD才是临时预占，BOOKED才有正式预约结果。本章展示明确带有“仅试算建议，未占用号源且未创建预约”。看到一条SSE的trial_ready事件，不等于拿到了可以直接成交的Plan，更不是预约成功。

## 2. Java怎样重建一份可信快照

### 2.1 读的是同一时刻的状态组合

实际调用链是：

```text
AgentReadOnlyController GET / events
  → Runtime.readSafeSnapshot 或 readSafeEventsPage
  → 单次 REPEATABLE READ, READ ONLY 事务
  → 本人/原登录/READ_ONLY用途核验
  → Run头H + Checkpoint链 + 精确primary账本
  → 对TRIAL_READY读取同连接当前FACTS_V3并比较
  → 同连接读取当前偏好，生成展示建议
  → 白名单SafeRunSnapshot / SafeEvent
  → 结束事务、释放连接
  → Streamer向网络发送
```

如果先读Run头H=10，随后另取快照内容却已经是H=11，再把它标成10发给客户端，客户端就会把已经包含第11步的内容当成第10步，造成重放或跳步。当前完整GET及snapshot/reset的内容与其headSeq来自同一完整读取。

readSafeSnapshot本身的**真实节选**：

```java
public SafeRunSnapshot readSafeSnapshot(Actor actor, UUID tenantId, UUID runId) {
    // D-M08-06 §2.1: Unified single REPEATABLE READ, READ ONLY snapshot for H, CKPT_V2, ledger, window & live FACTS_V3!
    return readSafeEventsPage(actor, tenantId, runId, -1L, 0).snapshot();
}
```

事务先验证有效PATIENT、同租户、患者归属、READ_ONLY用途及origin_auth_session_ref。新登录即使属于同一患者，也不能接管旧Run的流；跨患者不泄露其存在。原登录撤销后，后续页读拒绝，Streamer关闭，不继续发送新的业务帧。已经在途的旧字节无法追回，这不是SSE特有的例外授权。

### 2.2 业务阶段与有效性不能混为一谈

|validityState|当前读取含义|客户端应怎样理解|
|---|---|---|
|IN_PROGRESS|该Run仍在推进/等待等非终态阶段|可看进度或待决，不据此宣布方案有效|
|VALID|适用的完整性检查通过；TRIAL_READY还通过当前事实匹配|若有候选，可作为当前试算建议；仍未承诺资源|
|STALE|TRIAL_READY的订单修订/资格或FACTS_V3已变|候选不返回，需重新评估|
|RESULT_UNAVAILABLE|缺精确账本引用，或旧事实格式/查询窗口等必要信息缺失|不能用占位候选补齐|
|INTEGRITY_ERROR|Checkpoint链/投影或精确账本摘要不一致等|不展示可信候选/证明或人工指引|

VALID不是对所有阶段都做了完全相同的检查。当前TRIAL_READY分支检查精确结果摘要、当前订单资格和FACTS_V3；PROVEN_INFEASIBLE分支另做证明结果与IR的三方绑定。后者的VALID不能自动外推成此刻所有资源事实仍与原诊断相同。UNKNOWN终态也不能因validityState为VALID就改称“已证明没号”。

当前候选读取按Checkpoint中的primaryOperationKey定位账本，比较Checkpoint的primaryResultDigest、账本result_digest及对result_payload重算的TOOL_RES_V2三方摘要。不能取created_at最新的一条，因为那可能属于模拟或另一轮。第三章已解释精确绑定，这里用它保护展示来源。

对TRIAL_READY，缺FACTS_V3或窗口时降为RESULT_UNAVAILABLE；订单已有承诺或版本变化时STALE。当前事实比较的**真实连续节选**：

```java
if (storedFacts.equals(liveFacts)) {
    factsMatched = true;
} else {
    validityState = "STALE";
    conflictReasons.add("FACTS_CHANGED_RE_EVALUATE");
}
```

只有匹配后才从已验账本见证构造候选。资源已被他人占用时，不是给旧候选加一句小字仍让它可选，而是本次完整返回不填旧候选。

### 2.3 安全投影保留足够业务信息

SafeRunSnapshot含Run/订单标识、阶段、validityState、求解路径/证明域、Run版本/序号、必要预算、待决差异、候选逐项信息、澄清/冲突、人工指引和偏好提示。SafeCandidateItemView明确列检查名、服务起止、设备/房间/人员名及替代说明，不能靠占位“资源已安排”让患者同意。

Run版本、headSeq、checkpointSeq、订单修订和偏好version用十进制字符串输出，避免浏览器Number超过2^53后丢精度。游标仍须按完整整数比较，不能把"10"和"9"作普通字符串字典序比较。

Java选定DTO字段，增量事件也由内部kind/outcome映射为安全枚举及固定摘要；未知内部kind降为PROGRESS。原始utterance、token、owner、fence、SQL、patchOps等不直接序列化。AgentEventStreamModel还提供递归禁字段检查辅助。这个辅助检查并不是任意自由文本的隐私分类器；可信性主要来自受控字段和构造路径。

## 3. SSE重连究竟恢复什么

SSE是服务端持续向客户端发送文本事件的HTTP连接。它适合通知“Run又提交了一步”，不是执行命令的渠道。GET/SSE读取不会替用户接受条件，不产生预占，也不驱动正式写交易。

### 3.1 游标是runId/seq，不是时间戳

同一时刻可以有多条提交事件，所以按created_at续传可能漏掉同刻记录。当前Last-Event-ID使用runId/正整数seq；校验UUID归属、非零十进制及int64范围，错Run拒绝，c超过当前H返回409。

游标解析与重放计划在纯领域AgentEventStreamModel，真实事件页由Runtime在RR中取出。关键**真实SQL**：

```sql
SELECT seq, kind, outcome_ref, created_at
FROM agent_run_event
WHERE tenant_id = ? AND run_id = ? AND seq > ? AND seq <= ?
ORDER BY seq ASC
LIMIT ?
```

参数为本人租户、Run、客户端已确认游标c、本次快照头H和有界页大小。显式seq≤H保证同页不会混入更晚提交；只有已提交事件可见，事务回滚不会成为待发送历史。每次查询都释放连接，再发网络帧，不在SSE连接生命周期里一直持有PG连接。

### 3.2 planner的全部主要分支

|输入关系|动作|游标结果|
|---|---|---|
|首次无游标|snapshot，给当前完整可信视图|推进到该快照的H|
|c>H|409 CURSOR_AHEAD_OF_HEAD|拒绝，不倒退伪造|
|c=H且终态|HTTP 204，结束|已追平，无需再发|
|c=H且未终态|WAIT_LIVE，心跳及等待新提交|不变|
|0<H−c≤512|按连续页重放，每页最多64条|推进到实际发送的最后seq|
|H−c>512|reset，重新给当前完整视图|推进到新完整快照头|

首次连接到终态仍可收到一帧snapshot后关闭；只有携带已追平游标的终态重连才返回204。不能把这两个响应混成一个。

64/65和512/513分别代表分页边界和追平策略边界。例如gap=65时先发64条、再发1条；gap=512可最多8页，gap=513改发reset。reset不是删除数据库历史，而是本次不逐条补全部积压，用当前快照替换客户端本地投影。

如果页里缺一个序号、重复/错Run或越过H，planner报错，不通过“跳过去继续”制造连续性。以下为**真实连续节选**：

```java
long expectedSeq = clientCursor + 1L;
for (SafeEvent ev : pageEvents) {
    if (!runId.equals(ev.runId())) {
        throw new StreamProtocolException(500, "EVENT_RUN_MISMATCH", "Event belongs to wrong runId");
    }
    if (ev.seq() != expectedSeq) {
        throw new StreamProtocolException(500, "SEQUENCE_GAP_DETECTED",
            "Expected seq " + expectedSeq + " but got " + ev.seq());
    }
    expectedSeq++;
}
```

测试中的ClientStateFolder示范按seq去重/折叠；它不是已经交付的Vue组件。前端必须依据实际契约实现同样的基本规则，不能把后端测试辅助类当浏览器联调完成。

### 3.3 用真实整服场景理解重连

INT-05的组2实测：冲突Run头为3，首次得到snapshot /3；另一次带Last-Event-ID /1连接，精准补发/2、/3；拒绝后提交/4并推送增量。终态首次流200发一帧，再携带终态游标重连返回204。

这里的/1等是省略runId的讲解写法，不是完整请求头。它证明特定合成场景下的事件恢复，不能当任意网络、任意代理配置都不会重复。客户端仍要能去重，并只在成功处理后保存最后游标。

更重要的是，增量SafeEvent只是进度摘要，不附完整候选。当前事件页的轻量投影不会每次都做完整候选验真；收到TRIAL_READY后应读取完整GET，而不是拿历史页面里的候选直接成交。snapshot/reset则会另外读取完整可信视图，并用**这次完整视图的headSeq**构造id，避免旧页头与新内容不一致。

## 4. 长连接怎样不拖垮预约服务

### 4.1 有界连接和写线程

当前Streamer默认每个(tenant, principal)最多2路、单实例32路，超出429。计数用ConcurrentHashMap.compute原子修改，实例许可用Semaphore，关闭回调通过AtomicBoolean只释放一次。还有入口高成本准入；这些限制各有作用，不应称为跨实例全局32路硬上限。

streamPool与writeGuardPool均为有界ThreadPoolExecutor，使用SynchronousQueue；单连接生命周期默认120s、15s注释心跳、约250ms轮询，Worker本地更新信号仅作快速提示。等待使用小容量本地队列，PG事件仍是恢复依据，不依赖内存信号不丢。

5s慢写保护会完成/关闭emitter并尝试取消写任务；写许可只在真实网络写线程退出的finally里释放：

```java
} finally {
    // Permit released ONLY when actual network write thread exits!
    writePermits.release();
}
```

若阻塞底层没有立即响应中断，不能假称线程已回收再发新写任务。有界池和许可将损失限制在有限资源，可能拒绝新连接，而不是无限扩线程。并非已经证明所有网络栈都能在5秒内彻底回收。

### 4.2 大快照为什么不能携带一个假游标

序列化完整快照超过65536字节时，当前发送event: refresh，内容指向REFRESH_VIA_GET，**不带id**，然后关闭。客户端应GET完整数据，不能因为只收到“请刷新”就把Last-Event-ID推进到H，否则真正数据没处理就被视为已读。

真实构造节选：

```java
sendGuarded(emitter, SseEmitter.event().name("refresh").data(refreshBody));
emitter.complete();
return;
```

这里不复制整份超大payload。MAX_PENDING_BYTES=262144虽在领域模型有定义，不能据常量存在就声称Streamer已实现一套完整256KiB异步发送缓存；当前发送主要是逐帧受控写与超限refresh。

完整页面、SSE及重新连接都重验原登录；但每次读取之后到字节送达之间仍可能发生授权或资源变化，在途数据不能撤回。应用需以最新可信读取和最终交易锁内重验兜住业务，不能许诺网络传输期间事实永远不变。

## 5. 长期偏好为什么只保存上午/下午

本项目没有从患者原话自动推断疾病、设备偏爱或生活习惯。当前Memory支撑只是一项经本人显式同意的非临床时段偏好：MORNING或AFTERNOON。

它解决的是“合法候选已经有了，能否把更合我习惯的先提示给我”，而不是“替我改掉本轮明确条件”。用读时提示代替长期注入IR，有三个直接效果：

- 不因旧偏好删掉合法候选，也不扩大搜索权限。
- 撤销后不需遍历旧Checkpoint清理一份被复制的偏好。
- 不改变求解器实际目标、候选rank、正式Plan和授权对象。

代价也清楚：只有现成已验候选可排序，不能从候选集合外变出更多下午方案；没有保证全局最合个人偏好。

### 5.1 表结构与同意

V59的patient_booking_preference按(tenant_id, patient_id)一患者一行；无记录对应UNSET、version="0"，不会为所有患者批量创建默认偏好。

|字段|实际类型/约束|业务含义|
|---|---|---|
|tenant_id、patient_id|uuid，复合主键及patient复合外键|租户与患者归属|
|value|varchar(16)，可空，MORNING/AFTERNOON|只存枚举，不存聊天自由文本|
|state|varchar(16)，ACTIVE/REVOKED/DELETED|当前是否允许使用|
|version|bigint >0|并发编辑与防旧请求复活|
|updated_at|timestamptz|当前状态更新时间|
|consented_at、consent_principal_id|timestamptz、uuid，可空；principal复合外键|本次主动同意时间与账号|

V59关键**真实DDL节选**：

```sql
CHECK (
    (state = 'ACTIVE' AND value IS NOT NULL AND consented_at IS NOT NULL AND consent_principal_id IS NOT NULL)
    OR (state IN ('REVOKED', 'DELETED') AND value IS NULL AND consented_at IS NULL AND consent_principal_id IS NULL)
)
```

ACTIVE必须同时有值和同意记录；撤销/删除必须清空当前值及可移除同意元数据。数据库CHECK负责这些列的组合合法性，不能证明用户实际点过按钮，所以服务仍须要求本人本次consent=true。

当前Controller做节点级原始JSON类型检查，拒绝字符串"true"、数字1和数字型expectedVersion等隐式转换；这来自后续红测修正，不能仅说“ObjectMapper设严格所以一定安全”。写入口限制4KiB、角色PATIENT、租户来自路径且必须匹配认证，patientId来自服务端上下文，不允许替别人保存。

## 6. 保存、并发与撤销墓碑

### 6.1 不用盲目UPSERT

PatientTimePreferenceService复用IdentityService.withPatientHoldTransaction重验身份及原有事务机制，虽然名字带Hold，这里只处理偏好；**不会因此创建Hold**。单独偏好GET也复用该事务入口，并非本章所有GET都使用RR只读；嵌入Run视图时则在已有RR同连接读取。

首次expectedVersion="0"用INSERT ON CONFLICT DO NOTHING RETURNING；已有版本用条件UPDATE，影响0行即409。原始PUT不直接强行覆盖当前值。响应带强ETag和Cache-Control: no-store。

例如两页都拿到v1，各自PUT v1：其中一页更新到v2，另一页条件不匹配，必须刷新后决定，不覆盖第一人的选择。第一次创建的并发则由复合主键加DO NOTHING裁决，一个创建成功、另一个409。

### 6.2 为什么删除还要留一行

如果物理删除整行，旧页面的expectedVersion=0就可能再次插入旧偏好。当前REVOKE和DELETE都清值、清同意元数据、version+1并保留最小墓碑，区别在state表达用户意图，不承诺清除数据库备份。

删除要求强If-Match，如"2"；缺少返回428，弱ETag、通配符或格式非法400，旧版本412。撤销清值的**真实SQL**：

```sql
UPDATE patient_booking_preference
SET value = NULL,
    state = ?,
    version = version + 1,
    updated_at = clock_timestamp(),
    consented_at = NULL,
    consent_principal_id = NULL
WHERE tenant_id = ? AND patient_id = ? AND version = ?
RETURNING version, updated_at
```

下面是**合成状态变化表**：

|操作|表前记录|表后记录|旧请求结果|
|---|---|---|---|
|首次主动同意下午|无行，GET为UNSET v0|ACTIVE/AFTERNOON v1，同意主体/时间非空|另一份v0创建409|
|修改为上午|ACTIVE/AFTERNOON v1|ACTIVE/MORNING v2，更新同意|旧v1 PUT 409|
|REVOKE If-Match "2"|ACTIVE/MORNING v2|REVOKED/null v3，同意列清空|旧v0/v1/v2 PUT均不能复活|
|重新启用，读v3且再次同意|REVOKED/null v3|ACTIVE/指定值 v4，新同意|没有consent=true拒绝|
|DELETE If-Match "4"|ACTIVE v4|DELETED/null v5|旧"4"删除412|

错误语法/缺同意在写前拒绝，版本冲突不修改行；同事务身份重验失败不能提交偏好。每次操作只更新本人当前行，不新增历史值表，不写IR、Run、工具账本、正式预约或余额。日志不记录偏好值，案例仅用合成枚举。

撤销后的新读只能使用当前非ACTIVE状态；已经发出的旧HTTP/SSE内容不能追回。因此客户端按preferenceHint.version采用不低于本地已知版本的提示，写成功后主动刷新GET，不能用晚到的旧版本重新排列页面。

## 7. 展示排序怎样计算，又在哪些情况下不计算

### 7.1 对每项服务开始时间投一票

使用可信机构ZoneId，将每项serviceStart转为当地LocalTime：

\[
h(c)=\sum_{i\in c}\mathbf{1}[\text{start}_i\text{落入偏好时段}]
\]

MORNING为[00:00,12:00)，AFTERNOON为[12:00,18:00)，18:00及以后两者均不命中。这是当前产品枚举定义，不代表医院营业时间，也不从设备名或JVM默认时区猜测。

TimeOfDayPreferenceRanker按(-h(c), 原rank)排序，真实节选如下：

```java
scored.sort(Comparator.comparingInt((Scored s) -> -s.hits())
    .thenComparingInt(s -> s.candidate().rank()));
```

用**合成多检查候选**手算：c1原rank1，开始09:00与14:00，下午命中1；c2原rank2，开始14:00与15:00，命中2；c3原rank3，开始18:00与19:00，命中0。AFTERNOON提示[c2,c1,c3]，原候选列表及rank仍为1/2/3；这不是对完工时间或整段时长投票。

Runtime只返回preferenceHint.version及orderedCandidateAliases，原trialCandidates不改序。无改序时提示数组可以为空，意为无需额外建议，不能解释为“没有候选”。

### 7.2 当前轮条件优先，并且回退比较保守

只有偏好ACTIVE、候选VALID且非空、无待决/澄清/冲突、Checkpoint有效、当前条件不覆盖偏好时，才尝试生成提示。元数据缺失、别名重复、时区缺失/不一致等也回退。

当前isPreferenceOverriddenByConstraints不仅识别时间硬条件；活跃非HARD用户条目、pending、多于一个有序备选等也会停止提示。ALLOWED_WINDOWS、LATEST_FINISH、EARLIEST_START、SAME_DAY等用户条件触发回退，硬设备/人员限制本身可以不覆盖。这是保守读时条件，不是模型自行判断“这次应该忽略习惯”。

因此“明天上午必须完成”会覆盖下午偏好，即使保存的value仍为AFTERNOON。系统不删除长期行，只是不将它应用于本轮展示，更不会偷偷放宽上午要求。

### 7.3 两个版本轴为何都需要

合成例：Run headSeq=3、候选及账本摘要不变；偏好从ACTIVE v1变REVOKED v2。撤销并没有生成Run第4个事件；同样携带Run /3重连，终态可能204，客户端不能靠“没新事件”断定偏好没变。

完整GET在同一RR事务中重新读取偏好，所以返回preferenceHint.version="2"且空排序提示。偏好不写入旧Checkpoint或事实摘要，重启也不会从旧工作记忆回灌v1。旧Run进度版本与偏好版本分别比较，不把偏好变化伪装成算法重新求解。

INT-05真实组1保存下午偏好时提示[cand-2,cand-3,cand-1]，对应14:00/14:30/09:00；撤销后v2/null，真实OS重启后墓碑仍在。07的专项夹具排序曾为另一组顺序，不能把它与INT-05拼为一次运行。

原alias、rank、Run头、账本摘要及正式Plan均不改变。提交选择必须使用后续正式选项的真实optionId/planId；不能把“展示第一条”转换成字符串"1"提交。07测试验证/challenges拒收该显示下标，真正两步授权在第五章展开。

## 8. 算不出来时，人工指引能说到哪里

当前assistance仅针对通过适用完整性检查的PROVEN_INFEASIBLE、UNKNOWN、STOP_NO_PROGRESS、BUDGET_EXCEEDED，channel=OFFLINE_SERVICE_DESK。内容是“携本人检查任务单去本机构预约服务台核对”，不编电话、地址、时限或已经有人接单。

PROVEN_INFEASIBLE指引包含真实proofScope；UNKNOWN/预算/无进展明确“不代表无可用号源”。TRIAL_READY、INTEGRITY_ERROR、RESULT_UNAVAILABLE不生成这种指引。原先单行把Run.phase改成BUDGET_EXCEEDED就能得到VALID指引的缺口，08后续已补Checkpoint链/phase一致性检查，并新增真实低预算Worker正例。

这不是模块7/F17线上工单创建，不存在凭本章assistance自动派单、接单、结案的闭环。读取指引仍受本人及原登录保护。证明域仅按精确账本结果核验，不靠lastToolRef或最新行兜底；缺证据应不可用，不能用一句确定性文案掩盖。

## 9. 如何验证，哪些证据不能外推

以下是已有测试源码与原始记录的核对，非本轮新测试：

|关键场景|实际输入/断言|证据边界|
|---|---|---|
|连续重放/断线/重复|seed=80805的1000组领域Oracle，独立已提交顺序表与客户端折叠器比较；覆盖64/65、512/513、2^53及int64边界|验证重放计划，不是1000次真实网络故障|
|正式重连|INT-05 /1补/2,/3、拒绝/4、终态一帧后204、同人新登录拒绝|真实JAR/本地Python，不能称Vue已联调|
|事实漂移|05/06真实HTTP/GET/SSE snapshot重验，第三方占用或usage版本变化后STALE、候选清零|证明对应固定场景，不使旧在途帧自动消失|
|连接容量|05 r2：16患者各2路，32路有效，第33路429；同期普通预约仍可完成|单实例样本，不是无限连接或全局SLA|
|慢写/大帧|源码有5s写超时与>64KiB无id refresh；领域有边界测试|不能仅凭代码宣称完整真实慢网络/所有代理矩阵通过|
|偏好并发及撤销|07 t1两连接同版本1成功/1冲突；撤销/删除清列、旧PUT拒绝、再启用需同意、失权拒绝|真实PG/HTTP，版本墓碑防当前旧请求复活，不承诺清备份|
|同Run读时提示|07 t2改偏好但rank/alias/head/version/result_digest不变；撤销及新Runtime读取不复活|该专项“重启”只是新实例，未跑新JVM或主动reset矩阵|
|真实OS重启|INT-05 PID变化后偏好REVOKED v2仍为null|补充真实应用重启证据，不替代上条未测reset矩阵|
|输入类型与人工指引|08红绿测字符串"true"、数字expectedVersion拒绝；真低预算/伪改phase/账本三方绑定|区分真实业务状态与测试篡改负例，不把初版结论当最终|
|正式授权不按展示位置|07拒绝"1"当选项ID|只证明该错误引用被拒；完整交易留后章|

07初轮t2/t3存在夹具失败，后续3/3通过，不能改成首次全绿。05 r2全量infra曾有groupE既有错误，06阶段A才修复；本章不重新拼接各批数量。原记录性能数字按当时机器与并发口径保留，不从某次32路SSE推算生产吞吐。

本章的风险—机制关系可以简记为：旧候选→FACTS_V3重验；漏事件→seq有界重放；大积压→reset；大帧→无id refresh；慢连接→有界池/许可；旧偏好复活→版本墓碑+读时刷新；错选→真实对象引用与后续授权。每一项还要有对应反例，不能只因使用SSE或ETag就宣布安全。

领域复验入口示例（仓库根，**本轮NOT RUN**）：

```powershell
./backend/mvnw.cmd -B -ntp -f backend/pom.xml -pl medslot-domain "-Dtest=AgentEventStreamOracleTest,TimeOfDayPreferenceRankerTest" test
```

真实HTTP、并发、数据库及进程验证按原报告隔离命令执行。本轮只检查链接、真实节选、独立游标/投票/版本算例及diff，不调用收费模型、不读取密钥、不修改业务，不宣称外部AI试讲通过。

## 10. 从可信展示走向明确选择

本章闭合的是“现在可以相信哪些展示信息”。客户端应在进度事件后获取可信完整视图，正确处理STALE/不可用，按独立偏好版本接受提示，始终保留候选真实身份。第五章将说明如何从TRIAL_READY准备正式选项，以及为何预占和确认需要两次绑定具体视图的授权。

进一步追问：偏好撤销后为何SSE可能204？reset为什么不等于漏业务？refresh若带id会造成什么错误？为什么rank1与展示第一条可能不是一个对象？这些问题能用本章的两套版本、快照头及投票算例直接回答。

## 溯源

- [取材指南](../../项目设计/模块8智能预约教学阅读指南.md)、[只读会话与SSE设计](../../项目设计/本人只读协商会话与可恢复事件流.md)、[偏好与指引设计](../../项目设计/智能预约本人时段偏好与人工协调入口.md)。
- [05及06勘误](../../验证记录/D-M08-05-本人只读协商会话与可恢复事件流.md)、[07及08整改](../../验证记录/D-M08-07-智能预约本人时段偏好与人工协调入口.md)、[INT-05](../../验证记录/系统联调-D-INT-05.md)。
- [Runtime](../../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/agent/RecoverableAgentRuntimeService.java)、[SSE Streamer](../../../backend/medslot-server/src/main/java/com/medslot/server/agent/AgentRunSseStreamer.java)、[事件模型](../../../backend/medslot-domain/src/main/java/com/medslot/domain/agent/AgentEventStreamModel.java)。
- [偏好Controller](../../../backend/medslot-server/src/main/java/com/medslot/server/agent/PatientTimePreferenceController.java)、[偏好服务](../../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/agent/PatientTimePreferenceService.java)、[排序器](../../../backend/medslot-domain/src/main/java/com/medslot/domain/agent/TimeOfDayPreferenceRanker.java)、[V59](../../../backend/medslot-infrastructure/src/main/resources/db/migration/V59__patient_booking_preference.sql)。
- [事件Oracle](../../../backend/medslot-domain/src/test/java/com/medslot/domain/agent/AgentEventStreamOracleTest.java)、[偏好测试](../../../backend/medslot-server/src/test/java/com/medslot/server/agent/AgentTimePreferenceAndAssistance07E2EIT.java)、[排序单测](../../../backend/medslot-domain/src/test/java/com/medslot/domain/agent/TimeOfDayPreferenceRankerTest.java)。


后续正文：[第五章：新单两步授权与预约结果恢复](第五章-新单两步授权与预约结果恢复.md)。
