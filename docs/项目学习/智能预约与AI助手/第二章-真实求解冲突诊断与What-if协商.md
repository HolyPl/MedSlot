# 第二章：真实求解、冲突诊断与 What-if 协商

本章回答患者最关心的两个问题：“按我说的条件为什么排不出来？”“如果我只改一个条件，真的能排出来吗？”覆盖F12-01～10及相关安全终止语义，核心为C5，复用模块3的C2/C3。

建议与[第一章](第一章-从患者原话到可信ConstraintIR.md)一起阅读：上一章说明原话如何成为有来源、强度、版本和摘要的Constraint IR。本章提供必要复习：HARD/PENDING限制合法结果，SOFT不缩小硬域；USER_DRAFT与USER_CONFIRMED是修改权限来源，修改条件与授权正式预约是两个过程。这里解释到得到可信试算和重新协商，不展开预占/确认事务。

事实取自当前ReadOnlyNegotiationService、OrderCandidateFacade、ConflictDiagnosticsAndWhatIf、Runtime及相应测试/后续勘误。本轮只写教材、静态核对，不重新执行后端、数据库、Python进程或付费模型测试。

## 1. “没有找到”不等于“根本不存在”

承接一个合成需求：

> 明天完成两项检查，只能使用甲设备，最晚上午10点结束。

患者不应得到一句无依据的“医院没号了”，也不应在不知情时被改成10:30或换到乙设备。系统需要分别说明：

1. 当前条件有没有已验证方案？
2. 若无方案，是条件自身矛盾、当前有限候选域已证无解，还是计算尚未得出结论？
3. 若建议改到10:10，其他条件是否完整保留？是否真的重新求解并独立验证过？
4. 患者拒绝后旧条件是否仍在？患者接受后是否还要重新读取资源事实？

Java负责这些判断。Python负责受限语义提议，不能凭语言流畅制造一份时间表。What-if意为“在副本上假设修改后求解”，不是“已经替患者改了条件”。

本章把两套真实验证原型分开使用：

|原型|初始安排/条件|可说明什么|
|---|---|---|
|早期精确边界判例|A服务09:00～09:30，B服务09:40～10:10；各30分钟，依赖间隔10分钟|10:10含等号与严格小于10:10相差1微秒；单点解不能丢|
|08-08真实采样包的Java/PG回放|两项各10分钟，工作起点09:45，前置间隔300秒|最早一条见证为09:45～09:55、10:00～10:10；只调截止仍保留甲设备、日期和同日|

后者是已采样结构化提议的离线回放，不是正式应用每次调用DeepSeek；INT-05整服使用本地确定性Python。两套案例的日期、ID、来源和统计不能拼成同一次运行。

## 2. 在同一份权威事实里，比较条件变化

### 2.1 为什么不能每个假设各查一次库

假设原条件在10:00时没有方案，系统过两秒试算“改成10:10”，此时另一人正好取消预约。如果两次查询各取不同事实，系统可能把资源释放造成的改善归功于“放宽10分钟”。患者以为换一个条件就能成功，证据却不成立。

当前机制是短事务取快照，事务外复用快照做多次计算：

```text
正式只读Run的Worker
  → ReadOnlyNegotiationService.evaluateAndDiagnose
  → 校验原登录/租约、本人订单与修订、别名绑定
  → OrderCandidateFacade.readLeasedPatientAuthoritativeSnapshot
  → IdentityService.withLeasedReadOnlySnapshot：RR + READ ONLY
  → 冻结规则/配置 + 五类权威事实 + factsDigest
  → 结束只读事务，释放连接
  → 编译原IR、求解、验证
  → 同一快照上删除诊断/What-if副本
  → Runtime记录结果与待决；正式预约事实不变
```

同步的Actor重载使用readPatientAuthoritativeSnapshot；后台正式Worker使用LeasedReadOnlyRef重载，不构造管理员Actor、不从数据库找Token冒充用户。别名上下文和快照均需授权及绑定核对。授权与Worker代次的完整恢复协议留给第三章。

OrderCandidateFacade中，读取冻结配置后在同一个上下文读取权威事实，以下为**真实连续节选**：

```java
Snapshot cfg = reader.read(ctx, req, budgets);
AuthorityFacts af = AuthorityFactsReader.readInSameSnapshot(ctx, cfg, windowStart, windowEnd, false);
String fDigest = computeFactsOnlyDigest(tenantId, orderId, expectedRevision, cfg, af);
return new PatientAuthoritativeSnapshot(req, cfg, af, fDigest);
```

PatientAuthoritativeSnapshot含searchReq、cfg、facts、factsDigest。cfg代表本次配置/冻结规则，facts包含资源计划占用、患者阻塞、实际使用、耗材与配额等；缺少必要来源不能推定空闲。

同一轮的可行性计算使用这些已捕获事实。展示房间名称另有租户限定的查询，它是标签补充，不是重新读取另一份占用来参与反事实比较。不要因此误写成整个方法完全没有额外SQL。

### 2.2 三个摘要分别证明什么

|标识|当前含义|不能替代什么|
|---|---|---|
|irDigest|IR_V1规范条件内容摘要|不是用户身份或完整历史证明；版本仍单独校验|
|factsDigest|当前FACTS_V3权威事实向量摘要|不是资源锁，不冻结未来可用性|
|domainId / snapshotDigest|具体候选域、计算输入/快照的可追溯标识|改变条件后域可变，不能要求不同假设都用同一个domainId|

FACTS_V3覆盖机构/订单修订、时区/包络/完整性、绑定规则、资源安全/能力/兼容、日历维护、库存/配额及业务日、患者/单元占用日版本和实际使用主体版本等。当前编码排除墙钟asOf，所以仅时间流逝而事实未改不必产生新摘要；这不免除授权有效期和业务时间的独立检查。缺记录也不等同version=0。

比较What-if时固定的是factsDigest及捕获的权威事实，而不是所有候选域ID。跨轮则重读事实；一个旧见证不能承诺下轮仍可使用。

## 3. 从IR到真实求解，再到三道验证

### 3.1 编译结果不是一张预约表

ConstraintCompiler产生每项闭起点域、服务窗口、必选/偏好设备人员、截止和同日限制，并做DAG传播。设检查i时长为dᵢ，服务允许窗口[a,b)，则：

\[
s_i\in[a,b-d_i],\qquad s_i+d_i\le L
\]

含等号截止L对应最大起点L−dᵢ；严格截止则先把L转换成微秒上界L−1µs。若闭起点域为空，编译器可返回明确的条件逻辑冲突；若非空，仍不知道设备能力、日历、患者冲突和余额能否一起满足。

ReadOnlyNegotiationService将别名映射为Java内真实UUID，构造PatientConstraintInput。窗口使用原服务窗口，不能把“减过时长”的闭起点域再当服务窗口传入，导致二次缩短。当前入口请求topK=3。

随后OrderCandidateFacade.solveOnSnapshot复用模块3的精确路径，有限域先按每项32个候选构造，必要且预算允许时扩到128；普通路径优先Java，高复杂度可走独立CP-SAT路径。具体Java剪枝和CP数学建模已在模块3展开，本模块只讲如何使用其可信输入输出。

### 3.2 求解器FEASIBLE之后仍须验证

|层次|验证对象|为何不能省略|
|---|---|---|
|有限模型验证|选出的候选、任务覆盖、资源/数量/依赖和模型目标等|防求解适配或结果解释出错|
|原始业务事实重建验证|真实规则、资源组合、日历/偏移、患者与实际占用、库存/配额等|防候选编译漏掉业务限制|
|原始IR独立重放|患者日期/设备/人员硬条件、截止等；软偏好命中|防IR→PatientConstraintInput的映射遗漏或精度损失|

前两层复用IndependentScheduleVerifier及FixedScheduleVerifier等模块3机制；IR重放使用ConstraintCompiler.verifyCandidateAgainstIr，逐条检查原条件，并非再次信任求解器的自报状态。类名仍叫Compiler，但重放走单独检查逻辑，不直接把“编译成功”当验真成功。

例如原话是“严格10:10前完成”，若下游只收到10:10这个Instant而丢掉inclusive=false，求解器可能返回恰好10:10结束的候选。原IR重放必须拒绝它。当前服务有如下**真实连续节选**：

```java
if (rawCandCount > 0 && verifiedViews.isEmpty()) {
    EvalRecord rec = new EvalRecord(activeBranchId, domId, snap.factsDigest(), eng,
        EvalStatus.UNKNOWN, ProofScope.NONE, solveRes.domainTruncated(), "VERIFICATION_FAILED");
    if (isPrimary) primaryEval[0] = rec; else simulationEvals.add(rec);
    return new BranchEvalOutcome(EvalStatus.UNKNOWN, ProofScope.NONE, solveRes.domainTruncated(),
        "VERIFICATION_FAILED", List.of(), null);
}
```

“所有候选被验真拒绝”只能说明当前计算链没有可信结果，不能推出业务无解。若部分候选通过，可返回通过者；不满足硬条件的候选不混进展示。

### 3.3 对外状态与证明范围必须一起看

|结果及附加信息|能够说什么|不能说什么|
|---|---|---|
|FEASIBLE + 已验真见证|找到至少一个满足当前条件的试算|已预占、已预约、连续域最优|
|PROVEN_INFEASIBLE + CONSTRAINT_LOGIC|本次条件编译发现矛盾，如起点域空|医院未来所有日期均没号|
|PROVEN_INFEASIBLE + FINITE_DOMAIN|当前有限模型中无解|全部连续时间和全部合法资源组合无解|
|UNKNOWN + NONE + reasonCode|超时、预算/完整性/验真等因素下未得到结论|无方案、应当删检查或偷偷放宽|
|FEASIBLE且domainTruncated=true|即使采样截断，已找到并验证一个方案|候选召回完整或最优性已证明|

ProofScope枚举还包含EXACT_DOMAIN，领域测试可使用独立完整小域作证明；当前真实门面的求解结果标FINITE_DOMAIN，不能因为枚举存在就宣称真实PG路径给出了连续域完整证明。completenessError分支直接返回UNKNOWN；普通domainTruncated另有标志，须和结果一起呈现。

响应同时保存primaryEval与simulationEvals：原始条件无解、What-if有见证时，响应的原始状态仍是无解，建议另列，不让后一次模拟的engine/domainId覆盖原始求解归属。

## 4. 如何找出冲突相关条件

### 4.1 先分清H与U，才能谈删除

令H表示不允许讨论的事实与机构硬规则，U表示可讨论的活跃用户限制，S表示软偏好。诊断要解释H∧U为何不可行，而不是改写H。

ConflictDiagnosticsAndWhatIf把SYSTEM_LOCKED或relaxation=NEVER排除出用户删除列表；H还包括外部权威规则、日历、占用与数量事实，不只是IR中的锁定条目。它先评估完整原集合；原结果可行就直接返回，原结果UNKNOWN就停止诊断，不把未知强行解释成冲突。

当移除用户硬条件后H单独也已证空，代码返回systemRulesInfeasible。这个名字表示当前背景事实下，光讨论这些用户条件也不能解决问题；**可能只是资源已有占用，不表示医院规则写错**，且仍限hRes给出的证明域。

### 4.2 删除法怎样缩减

朴素办法是枚举U的所有子集，最多2的|U|次方；当前用确定性、有预算的删除法：

1. core初始取全部可讨论用户硬条件，按ID排序。
2. 试着从当前core删掉一条c，构造模拟副本。
3. 若删后仍在相同证明范围下已证空，c不是维持当前冲突所必需，可从core去掉。
4. 若删后有已验证方案，c应保留。
5. 若UNKNOWN，保留c并标记不完整；不能当作“仍无解”。
6. 预留What-if预算，达到边界停止。

以下为删除循环的**真实连续节选**：

```java
if (r.status() == EvalStatus.UNKNOWN) {
    incomplete = true;
} else if (r.isProvenEmpty() && r.proofScope() == base.proofScope()) {
    core.remove(c);
} else if (r.isVerifiedFeasible()) {
    verifiedDeletions++;
}
```

下面是**固定小模型的教学评估表，不是PG日志**。假定c1=同日、c2=甲设备、c3=10:00硬截止；搜索日已经固定，因此c1在这个小域中冗余，乙设备有较早方案：

|测试集合|评估结果|core变化|
|---|---|---|
|H+c1+c2+c3|已证空|初始{c1,c2,c3}|
|H|可行|背景本身可行|
|H+c2+c3（删c1）|仍已证空|移除c1，剩{c2,c3}|
|H+c3（再试删c2）|可行|保留c2|
|H+c2（再试删c3）|可行|保留c3|

结论是“甲设备与10:00截止在这个域中共同造成阻塞”，不是建议直接删除甲设备。缩减产物只是解释对象；真正What-if仍要回到完整c1/c2/c3集合。

“极小”意为再删除一条就不再维持该冲突，“最小”意为所有冲突集合里条数最少；删除法即使证明了极小，也不等于基数最小。动态采样时即使proofScope枚举都为FINITE_DOMAIN，也不保证每次删除查询的全集完全相同，因此不应把该算法包装成通用最小不可满足核证明器。

### 4.3 当前代码的限制也要能看出来

- 基准domainTruncated时不做上述完整核缩减；任一删除UNKNOWN、预算提前停止等都会影响证明。
- 相同证明范围的比较目前是枚举值比较，没有独立核验两次domainId或连续全集相同。
- 单用户硬条件分支直接令verifiedDeletions=1，注释假定H已被检查可行；前面的H评估若为UNKNOWN，没有专门把这一情况传成incomplete。**这是本轮静态阅读登记的待核对项，未新增测试证明或修复。** 教材不将minimalCoreProven视为无条件证书，也不据它升级需求验收。
- 系统背景已证空和完整性不足应交回具体事实/范围解释，不鼓励用户无意义地让步。

这里指出的是实际保护范围，不能把设计里“最小冲突核”的目标文字当成已全面实现的保证。

## 5. What-if怎样得到“改成10:10可能可行”

### 5.1 从完整原集合复制，不从缩减核继续改

删除法为了定位原因可以暂时省略条件；反事实必须恢复完整原条件，只改被明确讨论的部分。否则系统可能在“日期和甲设备都丢了”的前提下得出10:10有解，再谎称只需放宽截止。

当前搜索两类邻域：

|邻域|实际修改|保持什么|
|---|---|---|
|显式有序备选|按(type, items)精确作用域替换主条件，再加入该备选局部条目|其他检查的同类型窗口、共享设备要求与SYSTEM_LOCKED条目|
|单条件放宽|只对允许讨论的某条条件构造副本|其余完整条件、同一factsDigest、原ConstraintSet|

当前支持截止延后、允许窗口末端延长、设备/人员硬要求转偏好、同日要求转允许跨日等有限模板。缺少更精确截止hint时，模板可能尝试加30分钟；这不是机构默认缓冲，也不是已证明的最小放宽量。每个模板结果仍需实际求解验证，没有见证就不作为已验证建议。

源码注释里有PAIR_RELAX，但当前没有生成双条件联合放宽的实现；建议最多返回两条，也不等于尝试了所有放宽组合。显式备选的构造还需要遵守其作用域覆盖语义，不能把编译器“主条件与指定分支合取”误作自动接受备选。

### 5.2 截止建议如何用见证收紧

对截止条件c，先在同一快照上只移除c，取得已验真的见证集合W。每条见证w中，只看c作用的检查集合I_c：

\[
L_{\mathrm{witness}}=\min_{w\in W}\max_{i\in I_c} E_i(w)
\]

例如返回两条见证，整单最晚结束分别10:10、10:25，则选10:10作一个更紧的可行上界候选。它是**已返回见证中的最好结束时间**，不是对全部连续安排做过完备最优证明。

实际取最晚结束及最小值的**真实连续节选**：

```java
Instant wMax = w.slotsByItem().entrySet().stream()
    .filter(e -> affected == null || affected.contains(e.getKey()))
    .map(e -> e.getValue().serviceEnd())
    .max(Comparator.naturalOrder())
    .orElse(null);
if (wMax != null && (minEnd == null || wMax.isBefore(minEnd))) {
    minEnd = wMax;
}
```

若evaluator还提供比它更紧的hint，代码可以在剩余预算内再试该hint；hint本身不是证明，仍需重新求解。真实门面当前返回的earliestUnconstrainedFinishHint一般为null，领域测试可提供hint，不能据测试注入宣称线上一定有全局最早完工下界。

最后回到完整原集合，只替换这一个截止，再评估一次。只有isVerifiedFeasible()才生成含witness、sameSnapshotVerified和executableOps的单条件建议。对于本例，保持日期、同日、甲设备不变，截止改到10:10，得到两项服务见证。

注意，服务截止与设备清理占用不同：患者10:10完成服务，不保证设备10:10立刻可以给下一位。资源准备/清理/缓冲由模块3精确计算和原始事实Verifier保护，不能为了让“10:10方案”通过而删除。

### 5.3 备选与排序的实际范围

备选覆盖曾经按类型误删其他检查窗口，后续已修成(type, items)匹配。M08S1ReviewRedTest专门用i1的后天窗口替换，断言i2共享窗口和甲设备条件仍在。这是受控测试evaluator的结构断言，不是所有后天真实资源都可用的证明。

建议排序按声明次序、改动硬条件数量、扩展本地日数、扩展分钟数、见证objectiveScore和suggestionId依次比较；当前objectiveScore来自见证makespan，不等同模块3全部字典序目标向量。实现是排序后截取前两条，虽然注释提到non-dominated，**没有另做Pareto支配过滤**。

此外，显式备选建议当前用的构造器没有填executableOps；Runtime只把第一条且带非空executableOps的建议建立成待决。因此“算法返回两条建议”不能推导为“正式页面已有两条都能一键接受的授权动作”。这项差异应保留在工程事实中，不替执行者补造能力。

## 6. 预算与记忆化：避免每轮无限求解

默认NegotiationBudget为最多8次评估、3次What-if、8000ms墙钟预算，另有无进展重复上限字段。每次真实调用还受Runtime持久预算预扣及计算门禁约束；这两个层次不能互相替代。领域对象中的maxNoProgressRepeats并不表示diagnoseAndSuggest自身已实现持久化无进展治理，第三章解释Runtime。

evalMemo在本次诊断内使用：

\[
K=\text{factsDigest}\;|\;\text{canonicalIrDigest}\;|\;\text{branchId}
\]

下面是**真实连续节选**：

```java
String key = factsDigest + "|" + cs.canonicalDigest() + "|" + br;
BranchEvalOutcome cached = cache.get(key);
if (cached != null) return cached;
if (solvesUsed[0] >= b.maxTotalSolves() || System.nanoTime() > deadlineNanos) {
    return new BranchEvalOutcome(EvalStatus.UNKNOWN, ProofScope.NONE, false, "BUDGET_EXHAUSTED", List.of(), null);
}
solvesUsed[0]++;
BranchEvalOutcome out = evaluator.evaluate(cs, br);
// NEVER negatively cache UNKNOWN (§5)
if (out.status() != EvalStatus.UNKNOWN) {
    cache.put(key, out);
}
return out;
```

这样，删除诊断已经计算过“去掉截止”，后续取见证可复用相同结果；没必要再向求解器问同一个问题。Map仅活在这次调用中，不是Redis或跨患者共享缓存。UNKNOWN不被当负缓存保存，下次有更多预算仍可尝试，不能把某次超时永远变成无解。

冲突核阶段在maxTotalSolves−maxWhatIfSolves附近停止，为反事实预留空间。计数要准确理解：solvesUsed是实际evaluator缓存未命中调用数，可能包含编译阶段发现矛盾的评估，不等于CP进程启动次数；whatIfUsed是反事实尝试计数，不含所有辅助删除评估。

服务层还计算单轮剩余时间及单次上限，单次名义预算不超过3000ms，并设置50ms最小值；编译、构域、校验及协作式检查都有开销，所以不能把8000ms写成外部进程强杀式严格响应上限。遇到预算失败应返回对应UNKNOWN/安全终止，不能“先把旧缓存当作成功”。

复杂度也因此有界：删除法约按用户条件条数线性增加评估请求，反事实最多有限模板；真正每次求解的代价仍可能随候选组合指数增长，靠模块3搜索预算控制。相同输入在给定预算下的调用次数可核对，不能由此承诺固定延迟或模型效果。

## 7. 患者拒绝、接受及事实变化

### 7.1 一条建议怎样成为待决

Runtime只在确实有可执行操作时建立pendingDecision，保存原集合版本/摘要、policyDigest、contextDigest、精确patchOps、过期时间和展示摘要，计算DECIDE_V2。它表示“是否接受这次条件变更”，不是交易授权。

需要区分三个版本：ConstraintSet.version管条件；agent_run.run_version管协商进度；订单revision管合法检查及绑定。拒绝一条建议可能使Run版本递增，但IR版本/摘要不变。

### 7.2 成功与拒绝的数据变化

下表使用**合成符号**：R为Run版本，C为IR版本，F为事实摘要，P为待决摘要；不是实际哈希/真实日志序号。

|阶段|Agent状态/IR|Job及持久数据|正式预约事实|
|---|---|---|---|
|原条件无解，有10:10见证|WAITING_USER；C=2、截止10:00；pending=P|Job PARKED；结果账本/事件/Checkpoint记录原状态与建议|Hold/Plan/预约/资源分配/余额没有因只读试算改变|
|拒绝P|仍WAITING_USER；C=2及原摘要保留，pending清空；记录rejected digest|Run版本R→R+1，追加DECIDE事件/Checkpoint，Job仍PARKED|不变|
|在另一条合法待决上接受|IR精确补丁应用，C=3、截止10:10；RUNNING，pending清空|Run版本推进；Job READY；同根事务记录事件/Checkpoint并写唤醒Outbox|仍未预约|
|Worker重新求解成功|TRIAL_READY，当前事实下的已验证候选|记录新的只读工具结果和Checkpoint|仍没有正式预占/预约|
|新事实与旧结果F不符|展示应为STALE并要求重新评估|不得把旧见证当作VALID继续成交|实际资源状态以PG为准|

提交接受前，Runtime核对有效本人、原登录、Run版本、WAITING_USER、等待有效期、actionId/decisionDigest及Checkpoint链，并在锁内重新算DECIDE_V2。接受时才由宿主生成ConfirmedAction，交给上一章的补丁引擎；错摘要、错主体或旧版本都拒绝。不能先改10:10再补问用户。

更新Run头的**真实SQL节选**如下：

```sql
UPDATE agent_run
SET phase = ?, run_version = ?, head_seq = ?, checkpoint_seq = ?,
    pending_decision = NULL, waiting_expires_at = ?,
    outcome_code = ?, updated_at = ?
WHERE tenant_id = ? AND id = ? AND run_version = ?
```

参数分别为新业务阶段/版本/事件头、等待期限、ACCEPTED或REJECTED结果等；tenant_id和id限定对象，旧run_version防迟到写入。这个UPDATE位于已加锁的同根事务里，还要一起写event、checkpoint和Job；单独复制这句SQL并不能完整实现决策提交。相关事务任一步失败都不得只留下“条件已放宽”的半状态。

### 7.3 原登录、事实摘要和授权摘要不是一回事

DECIDE_V2绑定当时事实和具体变化，并不锁住之后的资源。当前submitDecision会验证存储的决策完整性；接受条件后由Worker重新获取权威事实再算。对结果展示，当前readSafeSnapshot在同一RR连接里读最新FACTS_V3，旧格式/缺窗口为RESULT_UNAVAILABLE，版本或事实变化为STALE。

所以“接受建议”不能保证原见证仍有空位。若患者乙刚抢占甲设备，下一次求解可能没有可信方案；系统应告知新结果，而非重放旧10:10见证制造预约成功。正式提交还需模块4权威短事务重验，后续第五章解释Agent如何获得两步交易授权。

草稿编辑又是另一条路：08-08及09补验的USER_DRAFT明确REPLACE可以直接重新试算，没有新增pending；已确认硬条件非收紧修改须宿主确认。不能把本节“接受反事实”用例当成所有草稿变更的强制流程，也不能把一个“好的”当作预占与确认的一揽子授权。

## 8. 数据库到底读写了什么

为了让本章独立可读，这里列出影响计算的真实子集。完整资源/交易表在模块2～4已解释，本章不复制全部DDL。

|表/数据|实际关键字段类型|本章的作用|
|---|---|---|
|exam_order_rule_binding / exam_rule_snapshot|同租户UUID绑定；revision；rule_ref；digest|读冻结规则及订单修订，不能读取另一版草稿代替|
|resource_allocation|tenant_id、unit_id等uuid；span tstzrange；active boolean|计划占用按容量单元扣除；半开区间|
|actual_usage|task_id/unit_id uuid；started_at/ended_at/protected_until timestamptz；usage_span tstzrange|实际进行中或保护尾段可以继续阻塞，不能只看原预约结束|
|stock_balance|consumable_id uuid；reserved/consumed/version bigint|结合耗材定义读实际可用量；initialQuantity不是余额|
|quota_balance|bucket_id uuid；general_held/general_used/version bigint|结合业务日桶定义及相应预留事实读权威配额；不由Agent扣减，不虚构余额列|
|occupancy_day_version|subject_kind varchar(16)、subject_id uuid、utc_day date、version bigint|UNIT/PATIENT日版本，参与变化检测|
|agent_run|run_version/head_seq/checkpoint_seq bigint；pending_decision/budget jsonb|进度头、待决及预算|
|agent_checkpoint|seq bigint；state jsonb；previous_digest/state_digest varchar(64)|IR/绑定/见证/拒绝摘要等结构化恢复状态|
|agent_tool_execution|operation_key/input_digest/context_digest varchar(64)；ir_version bigint；status varchar(24)；result_payload jsonb|只读意图和结果账本，不能冒充正式交易回执|

V40、V41为占用/余额及实际事实底座；后续迁移扩展候补及变更，不凭早期CREATE推断最终全表结构。V53建立Agent持久状态，后续V54～58补执行、原登录与展示边界。

纯ConflictDiagnosticsAndWhatIf不写库；ReadOnlyNegotiationService本身不创建Plan/Hold/预约。正式Runtime会写事件、工具账本、Checkpoint、Job并可能写Outbox，因此“只读业务试算”不能解释成“全系统零SQL写入”。05整服的只读患者预约为0与Runtime事件真实增长可以同时成立。

另一个常见错误是把试算CandidatePublicView当成schedule_plan.id。它含别名、domainId、snapshotDigest、各项服务时段、评分与偏好命中，仍是见证。后续准备授权执行时才建立特定用途的真实Plan，不能在本章流程中虚构一个Plan持久化步骤。

## 9. 证据怎样支持结论，以及哪些还没证明

|场景|实际构造与断言|结论与边界|
|---|---|---|
|10:10单点/严格截止|ConstraintIrOracleTest的固定窗口及10分钟间隔；含等号保留，严格上界差1µs拒绝；原摘要不变|领域固定判例，不与300秒回放混用|
|独立枚举差分|seed=80801，1000组；独立枚举不调用生产Compiler当oracle|D08-01记录830可行/170不可行、mismatch=0、hardLeaks=0；限定离散小域|
|真实只读Java/PG|ReadOnlyNegotiation01E2EIT：10:00无解，未经确认RELAX拒绝，确认后10:10可行，软截止未命中但可行|查询/验证可信，不代表预约已提交；该早期门面检查业务表和Outbox零变更不等于当前Runtime不写事件|
|备选不漏硬条件|M08S1ReviewRedTest记录每次传给evaluator的集合，断言i2窗口和共享设备仍在|验证复制/覆盖结构，不能推定真实备选资源可用|
|真实采样包回放|08-08：两项10分钟/300秒间隔，原D10:00，建议D10:10；拒绝保旧，接受后TRIAL_READY并检查日期/甲设备/同日及gap|离线包由真实模型采样，Java/PG回放；无新增模型调用，Hold/Plan/预约0|
|后续C2实际消费|09补验分别消费C2_r1/r2，保留非截止约束，截止10:10；草稿直接TRIAL_READY|不能把早期接受反事实当作C2消费，也不能编造再次确认|
|正式HTTP整服|INT-05：冲突WAITING_USER、拒绝保旧，再协商至TRIAL_READY；注入被拦、只读预约0|本地确定性Python；不是DeepSeek线上调用链或完整R5|
|核证明与建议全覆盖|本轮发现singleton-H-UNKNOWN分支、枚举域变化、双条件未实现/排序非Pareto等|静态待核对或明确实现边界，未运行新负例或修改代码，不宣称已修复|

已记录的D08-01最初40场景统计及中途17/23、21/23都有历史勘误；08-02 r2已用统一EvalScorer按sameTargetDenom=16统计singleVerified=14/16、mergedSingleVerified=16/16、multiVerified=14/16，待确认/变更需求等分列，负控送入同一评分器。不能从中途口径推导多轮收益；第八章再统一解释分母，确定性提取与真实模型评分继续分开。

若以后改算法，至少需要四种可证伪检查：基准UNKNOWN不能产生“已证无解”；单条件放宽后其他硬条件逐条保持；拒绝后IR与摘要原样保留；事实变化后旧见证不得当VALID。新增最小核声明还需补固定全集/完整判定条件及H-UNKNOWN单条件负例，而不只是assert一个true标志。

领域复验入口示例（仓库根，**本轮NOT RUN**）：

```powershell
./backend/mvnw.cmd -B -ntp -f backend/pom.xml -pl medslot-domain "-Dtest=ConstraintIrOracleTest,M08S1ReviewRedTest,ConfirmedHardReplacementTest" test
```

真实PG/Worker/Python回放必须按原记录的隔离依赖和命令运行；Linux CP-SAT沿已有容器证据，不在Windows加载JNI。本轮只做静态链接/真实节选核对与独立手算，不测性能、不读密钥、不外发模型请求，不升级模块验收。

## 10. 下一步：怎样把这次协商安全恢复出来

现在可以解释“原条件为什么失败”和“只改截止有何见证”，但尚未解释Worker在意图提交后崩溃、迟到Worker重写、重复消息或等待数小时后怎样恢复。下一章沿同一业务进入可恢复Runtime与工具执行账本，区分Run语义状态、Job租约、Checkpoint链、工具意图和权威回执。

修改本章算法时可先问：若删除某条件后得到UNKNOWN，为什么不能删它？若拿不到完整连续域，建议的最小性还能证明到哪里？若建议排第一却没有可执行操作，Runtime会怎样处理？这些问题比让模型多写一段解释更能揭示实际系统的正确性边界。

## 溯源

- [模块8取材指南](../../项目设计/模块8智能预约教学阅读指南.md)、[只读协商设计](../../项目设计/智能预约约束编译与只读协商.md)、[D08-01及勘误](../../验证记录/D-M08-01-智能预约约束编译与只读协商.md)、[08-08及后续回放勘误](../../验证记录/D-M08-08-智能预约模型提取与只读协商验收.md)、[09-02证据](../../验证记录/D-M09-02-预约与重排进度恢复及通知失败处置.md)、[INT-05](../../验证记录/系统联调-D-INT-05.md)。
- [ReadOnlyNegotiationService](../../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/agent/ReadOnlyNegotiationService.java)、[OrderCandidateFacade](../../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/availability/OrderCandidateFacade.java)、[ConflictDiagnosticsAndWhatIf](../../../backend/medslot-domain/src/main/java/com/medslot/domain/agent/ConflictDiagnosticsAndWhatIf.java)、[Runtime](../../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/agent/RecoverableAgentRuntimeService.java)。
- [ConstraintIrOracleTest](../../../backend/medslot-domain/src/test/java/com/medslot/domain/agent/ConstraintIrOracleTest.java)、[M08S1ReviewRedTest](../../../backend/medslot-domain/src/test/java/com/medslot/domain/agent/M08S1ReviewRedTest.java)、[ReadOnlyNegotiation01E2EIT](../../../backend/medslot-server/src/test/java/com/medslot/server/agent/ReadOnlyNegotiation01E2EIT.java)、[AgentModelExtractionReplay08E2EIT](../../../backend/medslot-server/src/test/java/com/medslot/server/agent/AgentModelExtractionReplay08E2EIT.java)。


后续正文：[第三章：可恢复Runtime与工具执行账本](第三章-可恢复Runtime与工具执行账本.md)。
