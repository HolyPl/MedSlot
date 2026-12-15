# 第三章：BitSet时间索引与精确性保护

下一篇：[第四章：Redis资源投影与缓存一致性](第四章-Redis资源投影与缓存一致性.md)。

核对日期：2026-12-15。模块3「资源检索与组合调度」，F04连续检索、合法组合与回源，核心C2。本章解释请求内JVM位图如何保持微秒精确性，依据当前`BitSetTimeGrid`、`BitSetAvailabilityEvaluator`、独立测试及D02后续整改证据。仅修改教学和工程记录，本轮没有重新运行Java、PG或性能实验。

建议把[第二章：精确区间与多资源共同可用性](第二章-精确时间区间与多资源共同可用性.md)一起交给Chat；本章仍提供必要的区间与事实摘要。第一章提供完整权威快照和患者入口。Redis日片编码、Lua和跨请求缓存留给第四章，不能把本章的请求内掩码当作Redis数据格式。

## 1. 为什么精确算法已经能算，还需要研究位图

患者小林要预约一项检查，设备、房间、人员和患者都须在完整占用期间有空。模块2的冻结规则给出时长、各主体准备/清理、合法组合及替代；模块3从同一个PG只读RR快照读当前配置、计划、患者冲突、实际使用、库存及配额。第二章按具体unit计算精确空闲，再转换为服务起点闭区间：

\[
Free_x=[l,r)\quad\Rightarrow\quad R_x=[l+b_x,r-d-a_x]
\]

一次查询可能展开很多合法组合和容量映射。相同设备unit、患者以及相同偏移会反复参与求交。研究位图的业务目的，是复用主体的时间约束，并以机器字批量排除不可能的时间格，减少逐映射的精确交集工作；它不取代资质/兼容检查，也不决定预约承诺。

代价也很具体：建图、保存原始精确段、克隆、交集、补查和输出合并都要时间和内存。短区间列表的双指针本来就快，因此不应预设BitSet必然更快。

当前事实：`OrderCandidateFacade`的患者正式入口调用默认精确`InternalAvailabilityEvaluator`；`BitSetAvailabilityEvaluator`通过策略接口复用同一套组合/数量编排，已有独立及真实生命周期验证，但不能描述成全部患者请求已经默认走BitSet。ADMIN配置诊断仍为`CONFIGURATION_ONLY / UNKNOWN`。

## 2. 先分清四种“1”，否则位运算没有业务意义

|表示|某位为1说明什么|能否直接宣布可预约|
|---|---|---|
|`FreeProjection.free`|某个时间格完全空闲|只能用于保守格点算法，还要容纳完整持续时间|
|`FreeProjection.touch`|格内至少有一段空闲|不能；片段可能不足，或不同主体的片段互不相交|
|`DualStartMask.allMask`（ALL）|整个起点格里的每个微秒都是该主体的合法服务起点|只保证该主体；各约束ALL交集才确定共同时间|
|`DualStartMask.mayMask`（MAY）|格内至少有一个该主体合法起点|不能；必须求共同精确起点|

free/touch表达的是**占用时间轴上的空闲格**；ALL/MAY表达的是**服务开始时刻的集合**。例如设备服务前还需准备，设备空闲09:00并不允许服务09:00开始。先扣偏移后才能得到起点集合。

同样，Redis资源日片表达公共UNIT的计划空闲，并且带精确残片；它既不是这里的ALL/MAY，也不包含患者、实际使用及数量限制。两套表示的计算位置、作用域和版本要求不同。

## 3. 时间轴、数组下标与机器字

### 3.1 网格不是新的预约硬规则

令原点O、格宽Δ，格号j对应：

\[
G_j=[O+j\Delta,O+(j+1)\Delta)
\]

业务使用整数微秒ε=1µs。起点格对应闭集合：

\[
B_j=[g_j,g_{j+1}-\varepsilon]
\]

默认实验Δ=300000000µs，即5分钟；另有1/15分钟和小微秒粒度测试。粒度用于加速表示，不限制患者只能每5分钟开始。`validateMicros`拒绝亚微秒输入，算术采用精确加减乘法检查溢出。

`BitSetTimeGrid`存`origin/deltaMicros/j0/j1/length`。真实构造片段：

```java
this.j0 = Math.floorDiv(startOffset, deltaMicros);
this.j1 = ceilDiv(endOffset, deltaMicros);
long lenLong = Math.subtractExact(j1, j0);
if (lenLong < 0 || lenLong > MAX_GRID_BITS) {
    throw new IllegalArgumentException("grid length out of bounds: " + lenLong);
}
this.length = (int) lenLong;
```

当前`MAX_GRID_BITS=1000000`。准备读取范围可能早于O：例如O为当地当天零点，readStart为前一日23:59，Δ=5分钟，则j0=−1。Java整数除法向0截断会错误得到0，所以使用数学floorDiv；ceilDiv以floorDiv/floorMod实现。数组下标是`j-j0`，不是数学格号j。

首末格超出实际读取边界的部分不能补成空闲。实际空闲和精确起点域来自完整读取范围，投影只置它们确实支持的位。网格覆盖边界只是容器范围。

### 3.2 BitSet如何批量处理

概念上，BitSet以long字承载位，64个格可由一次字级AND处理。若一日288格，单张掩码的5个long裸数据40字节；两个掩码裸数据80字节，尚未计对象、数组、原始精确段、键及工作副本。288位数学紧凑值36字节不能当作Java对象实际内存。

`and`会修改接收对象，因此实现复制第一张图，再逐张AND；共享缓存掩码不能被原地清位。`length()`是最高置位下标加一，不是业务逻辑长度N。全忙图length可能为0，但时间轴仍有N格；逻辑长度必须单独保存。

跨63/64位不应重新开始连续计数。当前用BitSet的`nextSetBit/nextClearBit`遍历连续段，不手写跨字移位；它不是另一个已经落地的自研SIMD/字移位实现。

## 4. 从“连续k格”理解保守算法

先用整格free作一个可解释的下界。对网格起点g_j，主体占用为`[g_j-b,g_j+d+a)`。为保证完整覆盖，左右各自向外扩格：

\[
p=\lceil b/\Delta\rceil,\quad q=\lceil(d+a)/\Delta\rceil,\quad k=p+q
\]

需要free的`[j-p,j+q)`全部为1。不能用`ceil((b+d+a)/Δ)`替代两侧独立取整：b=1分、d+a=9分、Δ=5分，实际跨起点前1格及后2格，共3格；总时长10分取整为2格会漏掉边界保护。

即使真实占用合法，向外覆盖整格也可能碰到同格中本来无关的忙片，因此这是保守下界，不保证找齐所有合法格点，更不保证找齐非格点起点。

### 4.1 暴力、滑窗和跳段如何对应

合成位串按左到右下标0～7：`11011110`，p=1、q=2，所以k=3。可用run为[0,2)、[3,7)。第一段太短；第二段支持j从4到5，输出仅下标4、5为1。

|长度3的滑窗起点|窗内零数|对应候选j=start+p|
|---:|---:|---|
|0、1、2|各1|不保留|
|3|0|保留4|
|4|0|保留5|
|5|1|不保留|

暴力对每个j逐位检查，约O(Nk)。滑窗维护零数量，移出旧位、移入新位，约O(N)。跳段直接找到连续1段[u,v)，若长度≥k，则：

\[
j\in[u+p,v-q]
\]

`consecutiveKRunJump`真实核心片段：

```java
int v = free.nextClearBit(u);
if (v > n) v = n;
if (v - u >= k) {
    int jLo = u + p;
    int jHi = v - q;
    if (jLo <= jHi) {
        out.set(jLo, jHi + 1);
    }
}
u = (v < n) ? free.nextSetBit(v) : -1;
```

BitSet.set右端不包含，所以闭起点jHi需加1。全空、k>N直接无点，k=1、尾段和跨字都由相同逻辑处理。项目保留三种实现互相对照，而不是只测一条固定长run。

### 4.2 为什么这条快路径不能代替精确检索

设备仅空闲[09:01,09:31)，服务30分钟，无偏移。唯一合法起点是09:01，5分钟网格找不到它。若把free下界为空解释成无解，就是假阴性；若把touch当free，又可能放行不够持续时间的短片，就是假阳性。

`evaluateConservativeGridPoints`单列为实验组E，仅返回格点单点。精确组D实际采用下一节的ALL/MAY策略，并不是先运行连续k再把三个点无限扩成连续区间。教材保留连续k，是为了理解位操作、保守性与对照，不能把未参与D路径的步骤算作D的加速来源。

## 5. ALL/MAY怎样保留完整起点集合

每个主体先从精确空闲归并并换算出闭起点集合R。对每段[L,U]，令lo=L−O，end=U−O+ε，把闭微秒域写成半开整数范围。投影公式为：

\[
MAY.set(\lfloor lo/\Delta\rfloor,\lceil end/\Delta\rceil)
\]

\[
ALL.set(\lceil lo/\Delta\rceil,\lfloor end/\Delta\rfloor)
\]

set右端仍为开；随后与[j0,j1)裁切并平移下标。真实`buildDualStartMask`片段：

```java
long lo = microsBetween(origin, r.earliest());
long end = Math.addExact(microsBetween(origin, r.latest()), EPSILON_MICROS);
long mayLo = Math.floorDiv(lo, deltaMicros);
long mayHi = ceilDiv(end, deltaMicros);
setClamped(may, mayLo, mayHi);
long allLo = ceilDiv(lo, deltaMicros);
long allHi = Math.floorDiv(end, deltaMicros);
setClamped(all, allLo, allHi);
```

U+1µs不可省：若闭域是[0,5]µs、Δ=5µs，格[0,4]全可行，格[5,9]有合法点5，MAY也必须置1。单点[L,L]同样会留下MAY，不被当成零长度删除。

调用方先合并相邻闭域：两个相差1µs的闭段在整数微秒集合中没有缺点，可以合并；差2µs则中间确有一个缺点，不可合并。`buildDualStartMask`不负责纠正任意未归并输入，尤其不能假设分段单独投影能总得到最强ALL。当前Evaluator通过`deriveSubjectStartRanges → mergeClosed`维持这个前提。

## 6. 用四个格手算确定、可能与精确恢复

下面采用合成微秒时间轴，O=0、Δ=5µs，以便完整枚举。两主体已含偏移的起点域：A=[2,17]，B=[4,14]。四格分别为[0,4]、[5,9]、[10,14]、[15,19]。

|格号|A ALL/MAY|B ALL/MAY|判定|恢复结果|
|---:|---|---|---|---|
|0|0/1|0/1|不确定：两者都可能，但不能直接放行|精确交[2,4]∩[4,4]=[4,4]|
|1|1/1|1/1|确定|[5,9]|
|2|1/1|1/1|确定|[10,14]|
|3|0/1|0/0|不可能|无|

按下标0在左的教学表示：

```text
A.ALL = 0110    A.MAY = 1111
B.ALL = 0110    B.MAY = 1110
certain  = 0110
possible = 1110
uncertain= 1000
```

确定run直接得到[5,14]；不确定run补查得到[4,4]；两者按微秒相邻合并为[4,14]，恰好等于A∩B。

反例：同一5分钟格内A只允许09:01～09:02，B只允许09:03～09:04，两张MAY都为1，却无公共起点。另一个反例：A截止09:02:00.000001，B恰从该时刻开始，精确交只剩这一微秒。只返回ALL会丢它，直接返回MAY则会放过整格非法时间。

## 7. 正确性来自三类划分，不来自“用了BitSet”

对同一个合法组合、具体unit映射和窗口约束，计算：

\[
possible=\bigwedge_x MAY_x,\quad certain=\bigwedge_x ALL_x
\]

\[
uncertain=possible\land\neg certain
\]

当前`intersectAndRecover`复制首图，再逐主体原位交到副本，关键节选：

```java
BitSet possible = masks.getFirst().copyMay();
BitSet certain = masks.getFirst().copyAll();
for (int i = 1; i < masks.size(); i++) {
    masks.get(i).andMayInto(possible);
    masks.get(i).andAllInto(certain);
}
BitSet uncertain = (BitSet) possible.clone();
uncertain.andNot(certain);
```

为什么不会隐性漏解：

1. 某主体MAY=0，则该格没有它的合法起点，共同解不可能在这里。
2. 所有主体ALL=1，则该格每点满足全部约束，可以整格输出。
3. 其余possible格不能判定有解与否，必须查原始精确列表。

三类覆盖全部格。只要投影上界不漏、下界不误放，并且第三类全部补查，就能恢复完整微秒起点域。不能因为已经有一个确定解，就跳过剩余不确定格；那会隐藏备选方案。

### 7.1 补查不是每格执行一次SQL

实现把连续uncertain格合并成run，将run转回闭时间段，再与每主体原精确域求交。`cursors[]`单调跳过已经结束的段，不从每个run重扫整个列表；最后与确定部分一起`mergeClosed`。整个过程使用同一请求的内存事实，零额外SQL。

`RecoveryStats.exactProbes`当前统计的是不确定**连续run次数**，不是格数、SQL次数或逐点检查数。`uncertainSlots/possibleSlots`统计的是当前策略调用的格数，Evaluator又对多个映射累计；不能当成整单唯一时间格比例而不说明分母。

输入必须有序且与掩码对应。`intersectAndRecover`校验列表数量和掩码长度/完整性，不会逐条证明精确列表与掩码确实来自同一域。信任边界的构建与封装仍然必要；不能随意把另一批列表传给同一张掩码。

## 8. 当前请求内复用怎样接上真实业务

```text
已授权RR快照 → 释放连接 → 单元/患者精确空闲
 → InternalAvailabilityEvaluator的合法组合、替代和unit枚举
 → BitSet StartDomainStrategy
     窗口闭域掩码
     + 每个患者/unit的精确起点域与ALL/MAY缓存
     → AND → 确定run直接输出、不确定run精确补查
 → 原编排的政策日切片、库存和普通配额初筛
 → 后续有限域/独立验证
```

`BitSetAvailabilityEvaluator.evaluate`把策略传给原Evaluator，不复制另一套组合合法性规则。每次新建随机scopeId和HashMap，`MaskKey`含scopeId、tenantId、patientId、subjectKey、fromStart、untilStart。相同unit相同偏移可跨映射复用；时长不同使untilStart不同，不能误用一张图。窗口掩码每次策略调用单独建立。

这个key没有列出所有配置/占用版本，安全理由是**Map只活在一次调用里，绑定同一批不可变输入**，不是已经实现跨请求版本缓存。把Map提升为static或跨患者共享后，原key与生命周期论证都不够，必须重新设计版本和隐私协议。

当前网格原点取首个有政策规则的当地日零点；缺政策时内部坐标可回落UTC。它只是选数组原点，不能把缺机构政策解释为允许预约：业务Evaluator和门面完整性门仍须拒绝缺政策/时区的正式候选。多时区政策也不能靠选择一个网格原点省略各自业务日规则。

### 8.1 数据库输入和输出的职责

位图类本身没有数据库表、Redis Key或业务写入。其业务输入摘要为：

|输入|真实来源/结构|必须保留的语义|
|---|---|---|
|父开放/休息/维护|V35/V36日历与维护，端点timestamptz|同租户、全范围读取，父安全另外筛选|
|unit计划|V40 `resource_allocation(unit_id uuid,span tstzrange,active boolean)`|按具体unit扣减，不按到期时钟自行忽略active行|
|患者计划与实际|`hold_item.patient_span`及V41 `exam_task`保护时刻|请求内患者私有，同患者换设备仍阻塞|
|unit实际|V41 `actual_usage.started_at/protected_until timestamptz`，保护上界可空|开放使用扣至readEnd，结束后保留清理|
|冻结时长/偏移|任务修订绑定的规则payload → Requirement|患者/设备/房间/人员分别换算闭域|
|当前数量|库存与配额余额/版本|在时间域之后检查；整单联合量还需调度模型|

活动计划的真实数据库保护是`EXCLUDE USING gist (tenant_id WITH =, unit_id WITH =, span WITH &&) WHERE (active)`；它不由位图替代。读取由第一章同连接RR保证一致，最终预占再次锁内重验。

合成变化：初始e1空闲[09:00,10:00)，30分钟无偏移起点[09:00,09:30]；另一患者提交计划[09:20,09:40)后，新快照空闲剩[09:00,09:20)与[09:40,10:00)，起点域为空，新的请求内Map应重建。旧图仍只对应旧快照，不可用于新请求。构建失败不会修改PG占用、余额、版本或事件；算法成功也不产生资源承诺。变化由真实写事务负责，BitSet只派生结果。

## 9. 损坏、超预算与真实实现的保护范围

`DualStartMask`构造时clone两张BitSet，记录逻辑长度与字数组的FNV风格校验和；不向调用方返回内部可写引用。`verifyIntegrity`重算校验和并检查最高置位没有超过逻辑长度。它可检测测试注入的翻位，但不是防攻击的签名，也不能发现“构建算法自洽地算错”。后者靠独立Oracle。

旧实现每次AND重复校验所有字数组；整改后在主体缓存构建时验证一次，调用`intersectAndRecover(...,false)`。默认公开重载仍逐图校验；调用false意味着上层承担对应信任边界，不能为提速随意省略。

当前保护与限制应逐条理解：

|情况|实际行为|不能额外宣称什么|
|---|---|---|
|格长越界/不支持网格|捕获特定输入/算术异常，转默认精确Evaluator|不是任意异常都能安全降级|
|注入坏图或主体索引估算超限|抛内部回退触发，最多再执行一次同快照精确Evaluator|不是用未知事实补空闲，也不是开启新事务补半份数据|
|必要权威源缺失或计算不完整|保留UNKNOWN/限制原因，由门面完整性门拒绝登记候选|精确回退不能把缺源变成READY|
|已经存在其他候选|仍恢复全部不确定run|有解不等于可以忽略漏解和缺片|

当前主体缓存估算的真实片段：

```java
long entryMem = bytesPerMask + 48L * exactRanges.size() + 256L;
long projectedMem = stats[2] + entryMem;
if (projectedMem > opt.memoryCapBytes()) {
    throw new BitSetFallbackTrigger("INDEX_MEMORY_CAP_EXCEEDED");
}
```

默认阈值32MiB，bytesPerMask为`16*wordCount+128`。这是局部估算，**不是JVM实际额外堆内存硬上限**：当前窗口mask在该计数之外，交集工作副本、临时列表以及精确域推导已发生的分配也不全部受此数约束。不能用“32MiB”宣称分配前已控制所有峰值。

预算也有当前限制：包装器记录tStart诊断，但没有将统一绝对deadline传入所有建图/补查循环；回退重新调用Evaluator，其内部在建立时间域编排时重新生成计算截止。外层OrderCandidateFacade有总截止检查，不等于此BitSet实验包装器已落实端到端共用一个截止点。因此本章只称“最多一次精确回退”，不称已经完成严格共享时限闭环；物化、临时内存和预算整改应由执行角色在当前关联批次按原门槛补验，B不改代码或降低设计要求。

## 10. 复杂度与什么时候会退化

设N格、W=ceil(N/64)、M个合法映射、每映射最多s个主体。主体精确起点的推导仍须读取/归并区间；位图不会免费消除这一步。

- 掩码AND约`O(MsW)`字级工作，加clone及统计成本。
- 连续run输出按实际run数及输出段计算；不确定run还要扫描相关精确列表并做交集。
- 主体签名复用高、确定格多时，可能减少重复精确交集；高碎片或多种时长偏移时，缓存复用降低、MAY多而ALL少，补查会接近精确法，再叠加建图与clone。
- 细粒度使N/W增大；粗粒度可能使不确定格增加。选择Δ不能只看位数，需测建图、补查、输出和业务总耗时。

当前补查用单调cursor避免重复跳过已结束的段，但一个跨多run的长段仍可能被访问多次，且会创建slice和acc。不能仅凭“用了单调游标”声称所有输入都严格只扫描每段一次。

真实历史缺陷值得保留：D02的`MEDIUM_LOW_5M`暴露跨午夜漏解，原因是先对相邻freeWindows分别扣时长，没有先归并。修复后`deriveSubjectStartRanges`先用ExactAvailability归并，再计算闭起点并mergeClosed。这里不是位运算错误，而是输入集合编译错误；即使ALL/MAY代码正确也会一致地漏掉真实起点。

## 11. 独立验证怎样证明精确恢复

|风险|实际测试|判断方式和证据边界|
|---|---|---|
|滑窗/跳段漏尾或跨字|`BitSetTimeGridTest.exhaustiveSmallBitstringsAllN1To10AndAllPQ`；随机位向量测试|N=1～10全位串与p/q组合对暴力扫描；随机10500组含0、63/64/65、127/128/129和276/288/300长度|
|ALL误放、MAY漏解、负halo|`microsecondSmallDomain2000CasesIndependentPointOracle`|实际2200组，seed20261217，Δ为1/3/7/64µs，窗口≤512µs；逐点truth数组验证ALL下界/MAY上界，完整输出与独立闭段逐项相等|
|非格点单微秒、DST、损坏|`singletonMicrosecondSolutionNonGridDstAndCorruptionDetection`|恢复09:02:00.000001单点；纽约23/25小时日分别276/300格；坏图被拒绝|
|真实业务变化后不等价|`BitSetIndexAndRemediationIT.bitSetExactEquivalenceAcrossFullV41LifecycleAndFaultFallback`|真实预占/确认/开始/完成各阶段比较规范域；坏图与16B估算阈值触发精确回退，不篡改业务事实|
|只比较数量掩盖错段|微秒Oracle和精确集合对照|同时检查缺失集合Exact减Result、误放集合Result减Exact；单纯候选数相等不足以通过|

纯Java测试的truth数组由原始小域逐点填充，不拿被测位图输出作预期；测试也复用了一些时间转换/merge辅助，所以它并非每个辅助函数都完全独立。关键集合判断、truth求交及输出逐项比较提供独立判据；还需要边界固定向量和真实输入差分共同支撑。

精确闭域的基数为`Σ(U−L+1µs)`，单点计1；代码以精确整数检查溢出。不能用连续长度U−L给单点计0，进而在误差统计里掩盖漏解。

[D02原记录及r2](../../验证记录/D-M03-02-多资源BitSet时间索引与精确回源.md)记载上述域单测4/4和生命周期专项3/3 PASS；原两轮宽回归均退出1，历史失败保留，后续专项通过不改写它们。第一轮503没有充分同请求异常链时，不把所有失败无条件归为时钟回跳；第二轮有ClockUncertain证据。B本轮只核对源与报告，不宣称复跑。

## 12. 性能实验究竟证明了什么

对照标签必须连同计算语义一起读：

|组|含义|
|---|---|
|B|批量PG参数SQL单元差集+精确起点|
|C|同批事实、Java差集+精确起点|
|D|Java差集+请求内ALL/MAY+全部不确定run补查|
|E|仅保守格点，输出范围不同，只作分解/召回观察|

D02探索性原实验，seed20261215、Windows/JDK21/PG17.9记录了以下P50，单位ms：

|形状|实际样本量|C|D|能成立的有限结论|
|---|---:|---:|---:|---|
|纯计算8映射/1日/每日2阻塞，5分钟|600|0.038|0.094|该样本D更慢，不预设优势|
|纯计算128映射/3日/每日24阻塞|300|1.680|3.395|原不确定格累计比例约60.1%，补查不可忽略|
|PG单一请求形状、并发1|每组60|74.27|72.93|观测接近，不能据此证明稳定整体加速|

这些是**整改前的探索数据，不是当前源码重新测量结果**。当时热循环重复哈希已在r2调整；不能一边引用旧耗时，一边声称它描述了当前代码的同一瓶颈。

原报告还有B/D约1.13倍和单片Redis冷热倍率，不能移作BitSet整体收益：B/C差异含数组SQL往返，D/C接近；未单独测量阶段前，不能把总耗时直接归因PG。当前基准源码PG组还在RR回调内运行Evaluator并在计时调用只消费候选size，与正式患者“先关读取事务再算”不同；原预检err=0也不是每次端到端计时都做完整结果校验。方法名/注释写A/B/C/D，不代表实际已测全矩阵。

最新D-M04-01B已有R3扩展及原生样本诊断证据，不再统一说“等待01B”；但方案D在当前[D-M04-02设计§2](../../项目设计/组合预约取消与原子改约.md)仍指出缺完整同负载R2 C/D/F门面对照。本章不把历史D06组G PASS或01B宽泛完成表述当作该矩阵已经关闭，也不为本次教材执行新压测。正式选路仍需公平负载、同精度、建图成本、失败/UNKNOWN分母、P50/95/99和有效吞吐，性能专题在第八章汇总。

## 13. 怎样修改而不破坏精确性

想改Δ，先重算N/内存和负j0边界，再跑ALL⊆truth⊆MAY与最终精确输出比较；不能只看连续k更快。想复用主体图，必须同时保留偏移/时长及请求作用域，不能只按设备ID缓存。想少做精确补查，必须证明被跳过的格是“确定”或“不可能”，不能因已有K个结果就把未检查范围写成完整。

建议手算第六节后将B的上界从14改为13：格2会变为不确定，最终必须恢复[4,13]，不能仍输出到14。再把A/B分别改为单点4和单点5，二者可能落入相邻格，但最终交必须为空。练习未作为生产测试执行。

本章按教学规范8.4～8.6核对业务、输入来源、关键代码、手算、失败和证据边界；没有外部Chat试讲。源码定位为`backend/medslot-domain/src/main/java/com/medslot/domain/availability/BitSetTimeGrid.java`、`backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/availability/BitSetAvailabilityEvaluator.java`及对应domain/infra测试。下一章才进入Redis公共日片、版本CAS和可靠重建；不要把本章请求内复用扩大成跨用户缓存或预约权威。
