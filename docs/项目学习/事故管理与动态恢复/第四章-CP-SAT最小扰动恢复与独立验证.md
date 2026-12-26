# 第四章：CP-SAT最小扰动恢复与独立验证

核对日期2026-12-26，B-M07-T04，模块7/C3核心，关联C1/C4及F10恢复优化/方案比较。承接[第三章：恢复快照与局部域](第三章-恢复快照冻结区与有界局部扩域.md)。本文依据RecoveryModel、CpSatRecoverySolver、RawFactRecoveryVerifier、子进程客户端与Oracle，不是第三方库API介绍。本轮后端/PG/Linux求解器/并发/性能测试NOT RUN。

## 1. “最小扰动”先明确什么不能交换

合成设备E故障，预约A需要恢复，可能移动阻塞预约B/C。不能只让A尽早而把其他患者随意推迟，也不能为少改时间把某个检查删掉。当前模型先尽量恢复更多受损预约，再依次减少未解决任务和受影响患者，最后比较时间、资源、等待和偏好。

这些目标只能在已编译的有限候选范围内比较；患者硬窗口、规则、冻结、实际事实和容量是硬约束，不是罚分大一点就可以违反。求解产生建议，不写正式预约，必须通过独立验证、运营/患者授权及最终事务。

## 2. 数学模型怎样映射Java对象

RecoveryProblem包含appointments、tasks、DAG边、totalBucketCapacityByKey和预算；RecoveryTask有原开始/时长/日期、frozen/损坏标志及RecoveryOption列表。Option携带具体开始、患者span、unitSpans、桶需求、偏移/资源槽/偏好指标与originalSentinel。

对任务i的候选k建布尔x_ik，对预约a建未解决布尔u_a：
\[
\sum_k x_{ik}=1,\quad x_{i,SENT}=u_a
\]
后一式用于非冻结任务；冻结任务只允许原哨兵。forceUnresolved预约固定u=1，不能未解决的普通扩域预约固定u=0。整约未解决时任务保留原安排，不拼成“同约一半恢复一半丢弃”的假完整恢复。

真实每任务选择约束（CpSatRecoverySolver.buildModel）：

```java
model.addExactlyOne(bm.x[i]);
```

start/end变量由所选候选的坐标加权等式派生，减去全域minStartUs避免绝对epoch微秒直接堆入巨大求和。相对坐标只为数值表示，不能改变实际日期/时区。候选总数默认16384、冲突团成员累计默认500000是建模预算，超限TRUNCATED，不冒充数学无解。

## 3. 哨兵为什么仍然占资源

故障来源可能已使现有事实互相风险重叠；若原哨兵之间也一概禁止共存，模型可能连“保持原状、交人工”都无法表达。因此当前冲突团区分：
- 新候选与新候选不可重叠；
- 新候选与任一原哨兵不可重叠；
- 哨兵与哨兵可保留已有重叠，但不把它们解释为已安全恢复。

例如u_A=1时A原unit段仍阻挡B新候选；不能把A未恢复当成其设备/库存全释放。模型/原始Verifier都须识别这一例外，结果中的未解决集合要向业务显式呈现。

原哨兵也是每个bucket的需求项。约束为：
\[
\sum_{i,k}q_{ikb}x_{ik}\le B_b+O_b
\]
B为真实可用，O为可参与重分配的旧未消耗预留。可用2、借回3，总上限5；A哨兵仍用3，则其他候选只剩2，不因“未解决”获得免费容量。已消耗/固定/外部预留不能借回。

DAG约束S_v−E_u≥gap在后继预约不是未解决时执行；保留原状哨兵不必重新证明已损坏旧计划符合新恢复目标。但正常恢复候选必须遵守前置，不能借哨兵例外放宽新医疗安排。

## 4. 冲突团如何从时间轴得到

按患者ID和具体unitId分别建候选区间事件。END事件先于同时间START处理，保证[09:00,09:30)与[09:30,10:00)可相接。活动集合的相交候选形成团，普通团加AtMostOne，比为每对相交候选都加一条可减少重复约束。

真实排序：

```java
events.sort(Comparator.comparingLong(Ev::timeUs).thenComparingInt(Ev::type));
```

活动集合若有新候选m1/m2及哨兵s1/s2，则加m1+m2+s1≤1和m1+m2+s2≤1；允许s1=s2=1，禁止任何新候选与其冲突。不是一个无条件m1+m2+s1+s2≤1。

时间例：候选X=[09:00,09:40)、Y=[09:20,09:50)、Z=[09:35,10:00)有三者共同活动段，至多选1；W=[10:00,10:20)不和Z端点相接产生冲突。

排序约O(M log M)，但当前ArrayList活动删除、团输出/成员遍历仍有额外开销；最坏不能只按排序成本称整个建模O(M log M)。成员预算是保护，耗尽返回TRUNCATED，不静默丢约束继续输出“可行”。

## 5. 七层字典序目标逐项是什么意思

RecoveryObjective.compareTo与CP层变量顺序一致：
\[
\min_{\rm lex}(U_A,U_R,C_P,\Delta_T,C_S,W_D,P_S)
\]

|层|实际业务量|
|---|---|
|1 U_A|未解决受损预约数量|
|2 U_R|未解决预约中原影响R目标任务数量，不是全院任务数|
|3 C_P|变动患者去重数量，同患者多项移动只算一次|
|4 Δ_T|非哨兵变动候选绝对时间偏移微秒总和，提前也计扰动|
|5 C_S|变动资源槽数量，由候选生成器按原unit集合计算|
|6 W_D|每患者每本地服务日的末结束−首开始−服务时长和|
|7 P_S|所选软偏好罚分总和|

第6层按服务起止，不是完整患者准备/清理span，不计跨夜长空档为同日等待；不同本地日分开聚合。不能照抄模块3的AddCircuit机制：本恢复求解器采用日内min/max和时长表达，无需引入相邻任务Circuit解释它。

手算方案X=(0,0,2,600秒,1,20分钟,5)，Y=(0,0,1,3600秒,2,40分钟,9)，Y在第3层已胜；不能因X时间更短把后层权重放大推翻。Z=(1,1,0,0,0,0,0)即使扰动0，也因未恢复一约输给X/Y。

## 6. 分层最优不是把权重乘到足够大

每层重新设minimize，只有OPTIMAL才把该层值加等式固定，然后继续下一层。真实代码：

```java
if (st == CpSolverStatus.OPTIMAL) {
    long optVal = solver.value(layers[layer]);
    built.model.addEquality(layers[layer], optVal);
    lastFeasible = solver;
    layersOptThisRank = layer + 1;
} else if (st == CpSolverStatus.FEASIBLE) {
    lastFeasible = solver;
    allOptimal = false;
    break;
}
```

FEASIBLE保留合法见证，但不能固定成已证全局最优继续谎称七层最优；UNKNOWN/预算耗尽也要分开。lastFeasible可能来自前一层，因此报告的layersProvedOptimal与目标向量/终态必须一起读，不能把非空solutions都叫OPTIMAL。

当前单线程搜索、固定seed20261217、presolve=false是已有guard/限定选择；oracle-54历史不能据此归因为已确认第三方通用缺陷。Linux Docker已验证原生运行，Windows回退不是原生兼容通过。

## 7. Top-K如何得到业务不同的建议

每rank重建模型，加入此前完整task分配排除：
\[
\sum_i x_{i,k_i^{old}}\le n-1
\]
最多3个rank，共用截止预算，不为每份方案重置全部预算。

底层CpSatRecoverySolver当前computeChangeSignature按choiceId映射及未解决集合去重。不同choiceId可能表达完全相同业务安排，不能把底层seenSigs叫成已完全按业务内容去重。RecoveryPlanService再调用computeCanonicalBusinessChangeSignature，按实际变化重算并去重，独立Verifier重算指标。

因此返回可能少于3份；若前三个底层rank里有业务重复，服务不会保证再无限求更多rank补足3份。后续rank最优是加了排除约束后的最优，allOptimal也涵盖实际求出的rank，不等于连续全域全部业务方案都已排序完。

## 8. 双层独立验证拦什么错误

RecoveryModel.verify不依赖CP变量求值，重新查完整task选择、冻结/哨兵/未解决、患者/unit冲突、DAG、数量并重算目标。它独立于求解器建模，但仍相信输入模型没有漏掉真实业务。

RawFactRecoveryVerifier.verifyAgainstRawFacts再回到CompiledDomain.rawFacts：核对任务全集、冻结、用户窗口/最新结束、同日、指定资源、合法组合/能力/资质、重建患者和unit区间、当前日历/外部busy、按IANA业务日重建耗材配额需求与原数量、DAG及目标。缺桶/时区不符明确失败，不用模型中的“有一个数字”代替事实。

反例：候选编译器漏掉设备清理5分钟，模型span09:00—09:30但原规则应保护到09:35，外部计划09:32开始。模型Verifier可因模型自洽通过，原始Verifier按规则重建后应拒绝。另例模型数量需求漏一项耗材，原事实重算桶量可拦截。

实际服务对每份solution依次检查两层，任一失败则本批UNKNOWN/RAW_VERIFIER_REJECTED，不把失败方案当最佳保留。raw验证仍基于所读快照、原始编译/配置结构和外部范围，不是独立再开一次最新数据库；最终发布还要重新锁内验证，不存在一个Verifier替代所有并发保护。

## 9. 进程隔离与状态，不把失败包装成无解

RecoverySubprocessClient选择可用Linux CP进程；否则组合数≤8192可用Java枚举，较大域走有界Java回退。无Linux不能报告CP实跑，Java回退有可行结果不等于同样最优性证明。

请求通过RecoveryWireProtocol传入domain/预算，子JVM运行CpSatRecoveryWorker，父进程限并发、等待响应，超时destroyForcibly，核验协议/请求/结果。协议失败、退出、挂起与数学不可行分开；进程启动和I/O等待有自己的开销，不等于CP内部elapsedNanos。

|结果|能证明什么|
|---|---|
|OPTIMAL|已求候选域/约束及层次中的相应最优证明，结合layers字段|
|FEASIBLE|有经验证可行见证，预算下尚无完整最优证明|
|DOMAIN_INFEASIBLE|当前有限模型不可行，不是全业务连续域无解|
|TRUNCATED|候选/冲突团预算等限制，不能丢约束制造成功|
|UNKNOWN/SOLVER_FAULT|无足够结论或求解/协议/验证异常，不放宽硬规则|

RecoveryPlanService对上层仍有READY/PARTIAL/MANUAL_REQUIRED/STALE映射，见第三章；不存在“CP说FEASIBLE就预约成功”。

## 10. Oracle为什么要区分两代

RecoveryModel.solveBruteForceOracle枚举小域并调用生产verify；seed70702与真实Linux CP-SAT比较了1000组、244可行/756不可行、mismatch0，但Oracle复用了验证逻辑，独立性有限。

后续seed70703测试从原始区间/整数与目标独立笛卡尔积穷举，不复用生产verify/solveBruteForceOracle，报告1000组、876可行/124不可行、最优匹配876、Top-K检查2091、mismatch0。两组分布和分母不同，不能合并成一组2000同质样本，更不能推导大域永远正确。

独立简化Oracle：任务A有a1(09:00—09:30,unit U)、a2(09:30—10:00,U)，B只有b1(09:00—09:30,U)。枚举2个组合，a1+b1冲突，a2+b1端点相接合法。再将a2耗材需求设3、桶上限2，则两个组合都不合法。该例验证独立期望，不调用被测冲突团自己算预期。

独立Oracle仍不证明真实快照构建、授权或发布事务全闭环，须结合真实PG/HTTP测试和后续发布反例。

## 11. R3结果怎样如实引用

[D02修正记录](../../验证记录/D-M07-02-局部最小扰动恢复与方案比较.md)区分两种seed70704入口：

|口径|样本|记录中的直接/局部/全局恢复|P50直接/局部/全局|
|---|---|---|---|
|Linux进程内求解矩阵|9格、270对|300/600、525/600、525/600|2576/6897/14023微秒|
|真实独立子JVM矩阵|9格、18对|20/40、35/40、35/40|2076278/2059139/2052002微秒|

分母为相关实验中目标预约，不是简单270或18；详看测试构造。子JVM约2秒成本会淹没局部求解内部差异，不可把第一行6.897ms写成真实独立进程或患者HTTP端到端延迟。

局部与全局相同恢复数是这些样本的结果，不是所有事故局部都能全局最优；局部改变患者数也高于直接策略，不能只报恢复率不报扰动代价。timeout=0与患者拒绝率NOT_RUN属于原实验当时口径，不据后续审批实现反推患者行为实测。

本轮不重跑模型或实验、不填新性能。原记录§15的缺配额/真L2/摘要修复在前后章节共同覆盖，不能用最初r1报告替代最终源码。

## 12. 本章自查与下一章

本章按8.4—8.6提供实际数学/数据结构、选择与哨兵、扫线/目标/Top-K、真实节选、手算反例、双层验证及Oracle/性能边界。纯求解不写数据库，持久化建议由第三章服务负责；不修改业务或D证据、不外部Chat试讲、不提交推送。

下一B-M07-T05「运营审批、患者同意与授权失效」可开始，解释建议如何成为具体授权，以及为什么授权齐备仍未改变预约，无需等待其他Agent。

续读：[第五章：运营审批、患者同意与授权失效](第五章-运营审批患者同意与授权失效.md)。
