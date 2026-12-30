# 第一章：从患者原话到可信 Constraint IR

本章解释患者的一句话如何成为Java可以检查、修改和编译的预约条件，覆盖模块8的约束理解部分（F11，C5）。事实依据为当前源码、D-M08-01及后续08-08、09-02、INT-05修正记录；本次仅编写教材，没有重新执行后端或模型测试。

读完应能说明：一句话中哪些内容可以交给Python提取，哪些必须由Java裁决；同一个截止时间为何有来源、强度、版本和摘要；为何“修改草稿”“确认放宽条件”“授权预约”是三个动作。下一章再深入真实求解、冲突诊断与What-if；Runtime恢复、SSE和交易授权分别在后续章节展开。本章已提供理解这条输入链所需的数据结构和数据库子集，不要求先打开源码。

## 1. 患者说了什么，系统实际可以替他做什么

使用下面的**合成教学案例**，不要把它当成某一次真实测试的逐帧录屏：

> 今天是2030年4月1日。患者已有两项合法检查，希望明天完成，只能用甲设备，最晚10点结束。

“已有”很重要：检查项目、时长、依赖、设备能力、机构规则由模块2及权威任务单给定。Agent不能从一句话创建医嘱，不能删去难排的检查，也不能把“只能甲设备”偷偷改成“甲设备优先”。患者身份来自服务端有效登录，不从句子里的姓名或模型输出认定。

本例机构时区为Asia/Shanghai。给定锚点后，“明天”才可以转换成4月2日当地零时至3日零时，即UTC的4月1日16:00至2日16:00；当地10:00则为UTC02:00。这里的日期和设备名称是教学输入，不是真实医疗规则。

若直接把原话交给求解器，会遇到四个具体问题：

- 求解器需要起点范围、设备集合等确定输入，不认识“明天”和“尽量”。
- 新一轮“改成10:10”可能只改截止，也可能误把设备限制丢掉。
- 一个旧页面确认的条件，不能覆盖另一页面刚更新的条件。
- 模型说“可以预约”，不能证明数据库中已经有预约。

因此实际链路先形成结构化条件，再试算，再选择及授权。Constraint IR是这条链中**可验证的中间表示**，不是预约凭证。

## 2. 正式入口：Python提出条件，Java拥有解释后的业务状态

正式只读入口是受identity profile及ro-stream开关控制的AgentReadOnlyController。默认关闭；开启后从认证上下文获得Actor，并交给RecoverableAgentRuntimeService。完整HTTP字段以生成OpenAPI为准，这里不另造接口手册。

当前可恢复链应读成：

```text
PATIENT有效原登录 + 本人合法检查单 + 原话
  → AgentReadOnlyController
  → RecoverableAgentRuntimeService：核对本人、版本、绑定对象
  → extractMinimizedOutsideTx：在事务外调用独立Python进程
  → IsolatedPythonAgentHost.extractMinimizedProposal
  → runner → 本地chinese_extractor
  → 受限补丁/澄清提议返回Java
  → Java持久化最小化输入与待处理操作
  → Worker恢复既有IR，ConstraintPatchEngine应用补丁
  → ConstraintCompiler编译 → 真实只读求解与验证
  → 结果/Checkpoint，不产生正式预占或预约
```

早期IsolatedPythonAgentHost还保留完整回合工具循环，不能把它画成当前Runtime的正式控制中心。当前Runtime取出提议后由Java继续驱动；没有把整个工作流决策权交给Python。

以下是Runtime事务外提取方法的**真实连续节选**：

```java
host.restoreConstraintSet(currentIr);
ExtractedProposal prop = host.extractMinimizedProposal(turnId, utterance, 5_000L);
if (!prop.protocolOk()) {
    throw new RuntimeExceptionEx(503, "EXTRACTOR_TRANSIENT:" + prop.errorCode(),
        "Structured extractor failed: " + prop.errorCode());
}
return new MinimizedInput(uttDigest, cpLen, prop.sanitizedOps(), prop.clarifications(),
    prop.unsupported(), prop.templateCode(), prop.framesUsed());
```

这里先恢复currentIr，意味着多轮是对已有条件的修改，不是每次从空集合重来。失败则返回受控错误，不拿空提议假装理解成功。5000毫秒是此提取调用的预算，不是整个求解或预约事务的总超时。

Python得到会话级o1、i1/i2、eq1、st1等别名和必要展示名；Java保留真实UUID与别名映射，后续重验绑定。Python没有数据库账号、患者Token或宿主ConfirmedAction。Host启动子进程时清理继承环境，只保留运行所需白名单。

**当前正式runner调用本地确定性中文提取器。** DeepSeek另有真实合成采样及离线回放证据，第七章再讲；不能把这条链写成每次正式请求都调用云模型。提取器也不是通用自然语言理解器：未支持的表达应澄清或拒绝，不应凭空补语义。

## 3. IR究竟保存什么

ConstraintSet是一次协商的条件集合；ConstraintEntry是其中一条有稳定ID的条件。合法任务单仍在权威业务域中，IR只引用它，不能取代它。

|实际结构/字段|类型或取值|为什么需要|
|---|---|---|
|ConstraintSet.schemaVersion|String，当前1.0|解释编码格式；不是业务修订号|
|setId、version|String、long|集合身份与补丁并发控制|
|orderRef、orderRevision、itemRefs|o1别名、long、i1/i2集合|固定是哪张合法单、哪个修订、哪些检查|
|policyDigest|64位十六进制摘要|绑定机构/检查规则上下文|
|zone、anchorAsOf|ZoneId、Instant|解释相对日期，避免随服务器时区漂移|
|constraints、orderedAlternatives|条目列表、有序分支列表|主条件与按序备选分别表达|
|pending、history|待确认ID集合、历史列表|记录未决条件与修改过程|
|ConstraintEntry.id、revision、status|c1等、int、ACTIVE/REVOKED/SUPERSEDED|后续精确修改某一条，不靠重新猜整句话|
|type、items、value|枚举、检查别名集合、类型化值|何种条件，作用于哪些检查，具体参数|
|strength、source、relaxation|三组独立枚举|是否限制结果、谁提出/确认、如何允许修改|
|sourceRef、scope|来源引用、CURRENT_RUN|追溯回合；不自动变成永久偏好|

数量边界由实现约束：最多10项检查、32条活跃约束、单补丁8个操作、3个有序备选，输入最多1024 Unicode码点，查询窗口最多7天。这些是当前产品预算，不是医学规定。一次说了超过预算的内容不能靠截断重要硬条件来“成功理解”；提取器和宿主各层需一起看，新增语言模板必须验证硬锚没有丢失。

### 3.1 强度、来源和放宽策略不能合并成一个布尔值

|维度|实际取值|业务含义|
|---|---|---|
|strength|HARD / SOFT / PENDING|必须满足 / 用于偏好评价 / 待定但不能被忽略放宽|
|source|SYSTEM_LOCKED / USER_DRAFT / USER_CONFIRMED|系统锁定 / 用户草稿 / 用户已确认|
|relaxation|NEVER / USER_CONFIRM_REQUIRED / DISCUSSABLE|不能修改 / 须用户确认 / 可讨论；仍受操作门禁控制|

“用户刚输入的硬截止”可以同时是HARD和USER_DRAFT：试算时必须满足它，但仍允许用户明确修改草稿。HARD不等于已经授予预约权限；USER_CONFIRMED也不等于已经授权交易。

PENDING不是“先不管”。ConstraintIr中的**真实节选**如下：

```java
public boolean isRestrictive() {
    return isActive() && (strength == Strength.HARD || strength == Strength.PENDING);
}
```

若把PENDING跳过，系统可能用用户尚未同意移除的条件换来可行解。当前编译器把它纳入限制，后续协商再处理待定原因。SOFT则不缩小硬起点域；例如“最好10点完成”可以得到10:10完成的合法方案，但需要诚实展示偏好未满足。

### 3.2 用稳定ID展示一次修改

下表是**规范化教学视图，不是提取器逐字JSON**。假定已形成三条约束，均作用于i1/i2：

|ID|类型与值|强度/来源|修改前|
|---|---|---|---|
|c1|ALLOWED_WINDOWS，4月2日当地整日|HARD / USER_DRAFT|ACTIVE，revision=1|
|c2|REQUIRED_EQUIPMENT，{eq1}|HARD / USER_DRAFT|ACTIVE，revision=1|
|c3|LATEST_FINISH，02:00Z，inclusive=true|HARD / USER_DRAFT|ACTIVE，revision=1|

设备是否能同时服务两项、是否有两项都能使用的合法组合，需要真实能力/规则验证，IR存在这条限制不保证有解。Python不能造一个不存在的eq99让它成为真实设备。

假设当前集合version=2、摘要为H2（符号标签，不是伪造的实际哈希）。用户明确将c3截止替换为02:10Z：

- REPLACE精确指向c3；c1/c2保留，c3的revision升为2。
- 成功后集合version=3，规范摘要记为H3；旧结果失效，必须重新试算。
- 这里的2→3只是展示一次操作；实际首次提取可能包含不同条数的操作，不能据此推导真实Run的版本号。

有序备选也不能揉成一个大OR：“首选明天，备选后天”应保留分支次序。当前编译器取主条件，并与指定分支的局部条件合取，不是把所有备选都并进同一次无条件搜索。怎样选分支及证明范围留给下一章。

## 4. 跨语言边界：格式正确还不等于意思正确

Python的StrictModel实际设置：

```python
class StrictModel(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
```

这能拒绝额外字段和不合类型的数据；不能证明“明天”取对日期，也不能证明一句“只能甲设备”没有漏掉。Java仍检查别名、检查集合、约束类型和值、修改权限及当前版本。现有DeepSeek采样中缺失硬锚的负例正说明结构合法与业务完整是两道不同门。

帧协议为MS_AGENT_RO_V1，使用JSON行，协议预算为单帧256KiB、单回合最多24帧。正式HTTP读取另有16384字节请求体限制；字节数、帧数、Unicode码点不是同一种计量。UTF-8中文常占多个字节，Java字符串长度也不等于Unicode码点数。

SourceRef包含turnId、startCodePoint、endCodePoint及可选quotedText。可校验的引用片段会与原输入比对；但不能宣称每条持久化条件都保存完整原话或都有完整文字证据。当前最小化链会移除原文，用摘要、码点数和受限操作继续工作；Worker生成的最小SourceRef可以没有quotedText。来源引用是追溯辅助，不是用户授权凭证。

时间提取还有一个必须知道的实际约定：当前中文提取器用“严格”决定排除等号，普通截止表达不因此自动排除等号。以下是**真实连续节选**：

```python
inclusive = "严格" not in primary_text
strength = "SOFT" if is_soft else "HARD"
relax = "DISCUSSABLE" if ("可以商量" in primary_text or "讨论" in primary_text or is_soft) else "USER_CONFIRM_REQUIRED"
```

所以本例明确采用“最晚10点结束，含10点”的含等号语义。不能在教材里按日常语言自行把“10点前”一概解释为严格小于10点，进而声称实现已经消除了所有语言歧义。修改提取模板时，应补截止等号、缺日期、设备重名及未支持否定集合测试。

## 5. 补丁如何避免旧请求覆盖新条件

ConstraintPatchEngine处理ADD、REPLACE、REVOKE、CONFIRM、RELAX、REORDER_ALTERNATIVES。补丁携带patchId、expectedConstraintVersion、expectedBaseDigest、操作及来源；需要时由宿主附带ConfirmedAction。

真实实现先查幂等回放，再校验版本与基摘要，然后在副本上应用整组操作。以下是**真实连续节选**：

```java
String baseDigest = current.canonicalDigest();
if (req.expectedConstraintVersion() != current.version() || !baseDigest.equals(req.expectedBaseDigest())) {
    return new PatchResult(PatchStatus.REJECTED, "VERSION_OR_DIGEST_CONFLICT",
        "Expected version=" + req.expectedConstraintVersion() + " digest=" + req.expectedBaseDigest()
            + " but current version=" + current.version() + " digest=" + baseDigest,
        current, patchDigest, false, List.of());
}
```

版本回答“你基于哪一次修改”，摘要回答“你基于哪份规范内容”。两者都匹配才接受新操作。IR_V1摘要使用域分离、UTF-8 NFC规范化、长度前缀、确定性字段编码和SHA-256；约束按ID排序，备选次序保留，时间规范到UTC微秒。它覆盖订单/规则/时区/锚点及条件语义等，**不包含setId、集合version和history**；因此不能用摘要代替版本检查，也不能称其为完整历史防篡改凭证。Checkpoint另有自己的摘要链。

例如两个请求都基于v2/H2：甲先改截止成功至v3/H3；乙再用v2/H2加条件就被拒绝，应读取当前状态重新决定，而不是自动覆盖。纯函数本身需要调用者同步更新共享引用；测试中的8线程竞争有外部锁，不能把这个单测说成数据库分布式CAS已经验证。正式Runtime还校验Run版本并在PG事务中落状态，后续第三章展开。

纯引擎IdempotencyLedger以actorKey/sessionRef/patchId为键，是内存Map：同键同载荷返回原结果，同键异载荷返回PATCH_IDEMPOTENCY_CONFLICT；回放不会重新使旧候选有效。它没有单独提供进程崩溃后的幂等性，持久事件/命令回执属于Runtime。修改教材时不能把两个账本混称“数据库幂等表”。

## 6. 同一句“改成10:10”，为何有不同结果

最容易误教的是把所有HARD修改都写成二次确认，或者把所有用户输入都视为允许放宽。实际要结合来源及操作：

|操作前条件|本次操作|无宿主ConfirmedAction的结果|
|---|---|---|
|HARD + USER_DRAFT，截止10:00|明确REPLACE为10:10|可以APPLIED，之后重新只读试算|
|HARD + USER_CONFIRMED，截止10:00|REPLACE为10:10|CONFIRMATION_REQUIRED，原集合及摘要保留|
|HARD + USER_CONFIRMED，截止10:00|REPLACE为09:50且证明是收紧|可保留已确认来源并应用|
|SYSTEM_LOCKED或NEVER|替换/撤销|拒绝，不以“讨论”获得修改权限|
|HARD（含草稿）|REVOKE或RELAX|当前实现另设确认门禁，不能套用草稿REPLACE规则|
|未确认条目|CONFIRM|须宿主提供ConfirmedAction，模型自报“已确认”无效|

“证明收紧”有具体实现，不是模型判断。截止从10:00到09:50，使允许结束时间集合缩小；最早开始则反向，时间窗口则检查包含关系；类型和检查作用域也必须一致。无法证明收紧就保守进入确认分支。REPLACE也禁止借修改把作用检查集合换成别的检查。

ConfirmedAction由Java宿主生成，绑定actor、setId、expectedVersion、baseDigest及patchDigest等。用户接受的是当前精确变化，旧确认、其他人的确认、对另一份补丁的确认均不能套用。确认失败时返回原ConstraintSet，不能先改时间再问用户。

一个代表性失败可以完全手推：

```text
输入：c3=已确认HARD 10:00；集合v2/H2；提交REPLACE 10:10，无宿主确认
引擎：发现非收紧修改 → CONFIRMATION_REQUIRED
输出：仍为c3=10:00、集合v2/H2；不产生新的合法“10:10方案”
正式库：没有因这份提议新增Hold、预约、资源分配或业务回执
后续：展示精确待决变化；用户拒绝保旧，接受也只是授权改条件及重算
```

最后一句不是授权预占。交易授权还必须绑定具体Plan/展示摘要等，且新单预占与确认是两个动作；后续第五章详讲。

09-02新增的ConfirmedHardReplacementTest对同一替换做false/true两种来源测试：草稿APPLIED，已确认HARD无宿主确认则CONFIRMATION_REQUIRED且集合/摘要不变。它修正的是教学理解边界。08-08补验里C2草稿替换直接TRIAL_READY、没有新pending是实际结果，不能重述成“第二次确认已通过”。

## 7. 编译：把条件转换成可计算的域

ConstraintCompiler从权威时长、DAG、baseWindow及机构时区获得CompileContext，按检查生成闭起点域和资源要求。它不是把原话再交给大模型解释一遍。

假设某检查服务时长d=30分钟，允许服务窗口为[09:00,11:00)，则服务起点为闭区间[09:00,10:30]。再加含等号截止10:00，得到[09:00,09:30]。严格10:00则在微秒精度下变为[09:00,09:29:59.999999]。10:00恰好结束是合法边界还是非法边界，由inclusive决定。

真实编译器先得到effectiveUpperUs，再减时长并与旧起点域求交；空交集返回冲突，最小起点等于最大起点则保留单点。设备硬要求进入requiredEquipmentByItem，偏好进入preferredEquipmentByItem。缺时长报MISSING_ITEM_DURATION，基础窗短于时长报BASE_WINDOW_TOO_SHORT，不补一个“常用30分钟”。

这些是条件域，仍需结合设备/房间/人员合法组合、日历、患者冲突、实际占用、库存配额等权威事实生成有限候选。编译通过不等于资源有空；有限候选搜索超时也不能反证全业务无解。下一章衔接模块3的真实求解与原始事实独立验证。

## 8. 数据保存在哪里，哪些表没有变

ConstraintEntry不是一张新增的数据库表。纯IR和补丁引擎操作Java不可变对象；正式可恢复入口通过Runtime保存结构化状态。V53建立的下列子集足以解释本章持久边界，后续V54～58扩展执行/原登录/展示等字段与状态，完整迁移链在第三、五章展开：

|表|实际关键字段及类型|职责/关系|
|---|---|---|
|agent_session|tenant_id/id/principal_id/patient_id uuid|会话归属；复合外键关联同租户principal/patient|
|agent_run|tenant_id/id/session_id/order_id uuid；order_revision/run_version/head_seq/checkpoint_seq bigint；phase varchar(32)；budget/pending_decision jsonb|一次协商的当前进度与版本；关联同租户会话和订单|
|agent_run_event|tenant_id/run_id uuid；seq bigint；kind varchar(40)；command_id varchar(128)；redacted_payload jsonb|按序事件，非空command_id有唯一索引|
|agent_checkpoint|tenant_id/run_id uuid；seq bigint；schema_version integer；previous_digest/state_digest varchar(64)；state jsonb|结构化IR、绑定、待处理操作等恢复状态；引用同序号事件|

Runtime实际把IR编码进state，不把原话当作事实库。**真实连续节选**：

```java
m.put("constraintSet", ConstraintIrCodec.encodeConstraintSet(ir));
m.put("boundObjects", boundObjects == null ? Map.of() : boundObjects);
m.put("factsDigest", Objects.toString(factsDigest, ""));
m.put("lastAttemptSig", Objects.toString(lastAttemptSig, ""));
m.put("budget", encodeBudgetMap(budget));
m.put("turnNumber", turnNumber);
m.put("logicalStep", logicalStep);
m.put("pendingOps", ConstraintIrCodec.encodePatchOps(pendingOps));
```

原话的摘要及码点数用于最小化输入记录；不应理解成保存可恢复的完整Transcript。quotedText允许为空与此一致。

V53下列**真实DDL节选**说明Checkpoint不能挂到另一租户或不存在的事件上：

```sql
PRIMARY KEY (tenant_id, run_id, seq),
FOREIGN KEY (tenant_id, run_id, seq) REFERENCES agent_run_event(tenant_id, run_id, seq)
```

event和checkpoint都有禁止UPDATE/DELETE的触发器；当前Run头指向新的序号，历史状态追加保留。应用层仍需验证链和当前头，数据库外键只能证明引用存在，不证明整个JSON语义正确。

把一次草稿修改的变化分层看，避免误以为只读就是完全不写库：

|层次|修改前|允许变化|保持不变|
|---|---|---|---|
|IR内存|c3=10:00，USER_DRAFT|成功替换成10:10，条目/集合版本推进|订单检查集合、c1/c2及系统锁定条件|
|Agent持久状态|当前Run头/既有Checkpoint|记录输入事件、待处理操作、后续新Checkpoint和进度；可能更新Job/工具账本|历史append-only事件不覆盖|
|正式预约事实|原有订单、占用和余额|本章只读协商不提交正式交易|Hold、appointment、resource_allocation及库存/配额业务余额不因补丁而变化|

反之，确认门禁拒绝时，**IR保持原集合**，Runtime仍可能记录待决事件；不能写成“整个系统零数据库写入”。D-M08-01早期纯只读试算的零副作用表断言，也不能照搬成当前Runtime不写Outbox/事件/账本——当前可靠工作流本来就会持久化自身进度。

## 9. 哪些已有证据，怎样修改后复验

这里核对的是已有测试源码与执行记录，本次不重新声明其运行通过。

|风险|已有验证怎么构造、断言什么|证据和边界|
|---|---|---|
|编译误删单点/忽略硬条件|seed=80801的1000组独立离散枚举，不调用ConstraintCompiler作oracle；比较可行性，覆盖单点和空交集|D-M08-01记录830可行/170不可行，mismatch=0、hardLeaks=0；限固定离散测试域|
|补丁竞争覆盖|8线程同基版本，外部同步调用引擎|ConstraintIrOracleTest断言1胜7冲突；是内存并发测试|
|重复补丁/错主体确认|同patchId同载荷重放、异载荷拒绝，错actor不许放宽|测试断言回放不恢复旧候选、待确认摘要不变|
|草稿与确认混淆|相同10:00→10:10 REPLACE，分别USER_DRAFT/USER_CONFIRMED|ConfirmedHardReplacementTest及09-02真实记录，两种预期不同|
|跨语言编码漂移|同一黄金向量在Java/Python计算摘要，严格Schema负例|D-M08-01记录两项Python校验通过；只证明该向量及已覆盖负例|
|恶意/失败提取|坏JSON、超大帧、子进程崩溃/挂起、伪确认、禁用工具|D-M08-01记录真实子进程注入；回收/拒绝，原IR不得被越权修改|
|正式链误当模型效果|INT-05用正式JAR、本地确定性Python及真实身份/数据库|证明应用链整服行为；不证明每次调用DeepSeek或通用语言理解率|

若修改提取器，可按下面顺序复验：先构造带日期/设备硬锚/截止的正负输入，检查操作是否完整及歧义是否澄清；再核对Java补丁权限与独立编译Oracle；最后执行正式只读HTTP/Runtime回归，断言结构化协商可恢复且正式预约零越权副作用。不要仅检查展示句子看起来“很合理”。

纯领域测试入口示例（从仓库根执行；**本轮NOT RUN**）：

```powershell
./backend/mvnw.cmd -B -ntp -f backend/pom.xml -pl medslot-domain "-Dtest=ConstraintIrOracleTest,ConfirmedHardReplacementTest" test
```

Python及真实PG/子进程测试使用原验证记录的环境与命令，不在无配置时假称集成通过。本章只做文档链接、源码节选和手算边界的静态核对；没有模型调用、性能测量、外部AI试讲或负责人掌握程度验收。

修改这一机制时最值得追问：若新加一个条件类型，Schema、规范摘要、补丁收紧判断、编译器、独立Verifier和Python提取中哪些要一起更新？若只改其中一处，哪条负例能首先发现条件被遗漏？下一章将用真实求解和反事实见证回答“条件完整了，为什么仍排不出来”。

## 溯源与后续阅读

- [模块8取材指南](../../项目设计/模块8智能预约教学阅读指南.md)、[D-M08-01](../../验证记录/D-M08-01-智能预约约束编译与只读协商.md)、[08-08及补验勘误](../../验证记录/D-M08-08-智能预约模型提取与只读协商验收.md)、[09-02](../../验证记录/D-M09-02-预约与重排进度恢复及通知失败处置.md)、[INT-05](../../验证记录/系统联调-D-INT-05.md)。
- [ConstraintIr](../../../backend/medslot-domain/src/main/java/com/medslot/domain/agent/ConstraintIr.java)、[ConstraintPatchEngine](../../../backend/medslot-domain/src/main/java/com/medslot/domain/agent/ConstraintPatchEngine.java)、[ConstraintCompiler](../../../backend/medslot-domain/src/main/java/com/medslot/domain/agent/ConstraintCompiler.java)、[ConstraintIrOracleTest](../../../backend/medslot-domain/src/test/java/com/medslot/domain/agent/ConstraintIrOracleTest.java)、[来源区分测试](../../../backend/medslot-domain/src/test/java/com/medslot/domain/agent/ConfirmedHardReplacementTest.java)。
- [RecoverableAgentRuntimeService](../../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/agent/RecoverableAgentRuntimeService.java)、[IsolatedPythonAgentHost](../../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/agent/IsolatedPythonAgentHost.java)、[正式Controller](../../../backend/medslot-server/src/main/java/com/medslot/server/agent/AgentReadOnlyController.java)、[V53](../../../backend/medslot-infrastructure/src/main/resources/db/migration/V53__agent_recoverable_session_and_ledger.sql)。
- [Python提取器](../../../agent/medslot_agent/chinese_extractor.py)、[Schema](../../../agent/medslot_agent/models.py)、[runner](../../../agent/medslot_agent/runner.py)。正式教学下一章为“真实求解、冲突诊断与What-if协商”，未写章节不建空文件。


后续正文已发布：[第二章：真实求解、冲突诊断与What-if协商](第二章-真实求解冲突诊断与What-if协商.md)。
