# 第七章：CP-SAT建模与分级求解

核对日期：2026-12-16。模块3/F05/C3，解释普通组合预约有限模型及隔离运行。依据当前CpSatOrderSolver、TieredOrderScheduler、CpSatWireProtocol、CpSatSubprocessClient/Worker及Linux原证据。本轮仅文档，业务、原生及性能测试NOT RUN。

建议与[第五章：候选与DAG](第五章-多约束候选生成与DAG传播.md)、[第六章：Java搜索](第六章-自研组合调度与搜索剪枝.md)一起学习。本章补齐必要模型信息，不要求学习OR-Tools内部SAT实现。ADR004已批准正常预约实验与分级平台限定范围，整份恢复决策仍有PROPOSED内容，不把普通预约目标直接套到事故恢复。

## 1. 为什么已有Java搜索还要接求解器

患者多项检查共享设备、人员、房间、耗材和配额。候选少时Java搜索启动成本低且便于解释；候选乘积大、冲突密集或数量桶紧张时，需要另一条可建模复杂约束的搜索路径。OR-Tools负责求解有限整数约束；MedSlot负责业务编译、授权、精确事实、目标、预算和独立验证。

求解器不读取数据库，不认识患者身份，也不写预约。模型即使返回OPTIMAL，也只能说明给定有限模型上的结论；候选采样遗漏、规则漏编译、查询后资源被别人占用，都不能由这个标签自动解决。

当前OR-Tools Java依赖位于独立medslot-solver模块，版本9.15.6755；纯domain没有JNI依赖。真实原生执行在Linux Docker中验证，Windows历史原生故障保留，不重新安装宿主运行库或继续排障。

## 2. 从Java选项到布尔变量

输入与Java路径一致：任务i的候选集合Cᵢ，每个候选c已有服务起点s_c、时长d_c、患者/每unit占用、当地日期、数量向量q_ck和软罚分p_c。相对时间用整数微秒，不能为了CP方便静默改成5分钟刻度。

定义x_c∈{0,1}表示是否选候选c：

\[
\sum_{c\in C_i}x_c=1,\quad S_i=\sum s_cx_c,\quad E_i=\sum(s_c+d_c)x_c
\]

每项恰选一个，不能让“少做一项”降低目标。模型为每task创建布尔组与S/E变量，通过addExactlyOne和线性等式绑定。业务窗口已用于候选过滤，模型也受硬窗口及合法有限选项限制。

合成例子：A有a1=[0,10)、a2=[10,20)，B有b1=[0,10)、b2=[20,30)。必须满足x_a1+x_a2=1及x_b1+x_b2=1；若同一患者，a1与b1重叠，增加x_a1+x_b1≤1。选择a2+b1时间相接，单就患者时间合法。

## 3. 资源互斥、DAG和数量各用什么约束

时间互斥通过患者及具体unit的半开扫线得到冲突团A，添加：

\[
\sum_{c\in A}x_c\le1
\]

当前源码使用addAtMostOne处理团，不是每个候选都创建可选IntervalVar并走NoOverlap。两者可以表达相关互斥，但教材必须说明实际实现。扫线同刻先处理结束，保护触边合法；同父不同unit分开，不把父容量错误当独占。

前置i→j、间隔g对应：

\[
E_i+g_{ij}\le S_j
\]

每库存/普通配额桶k对应：

\[
\sum_cq_{ck}x_c\le B_k
\]

三项各需1、桶只有2，即使两两都够，整单约束仍拒绝。配额按实际政策日选择具体bucket，不擅用保留池。strictSameDay则绑定各任务服务开始日期相等，单项跨午夜限制仍由候选及业务验证负责。

这些参数由PG权威快照编译：V38冻结任务/规则/依赖，V40余额和计划、V41实际使用等；求解子进程没有SQL或数据库连接。建模过程与失败均不改变allocation、库存预留、版本或Outbox，最终预占另走模块4锁内事务。

## 4. 分层目标为什么不能简单求加权和

普通预约限定目标为字典序最小化(D,P,W,H)：服务开始日期数、未命中软偏好数、同日相邻服务空闲、整体服务跨度。先减少到院日，再比较偏好，然后等待与跨度。不能用任意权重把跨一天与少等几分钟互换。

日期变量y_d等于该日所有候选选择变量的OR，D=Σy_d；当前常规写法是x→y以及y≤Σx，使y既不漏计也不无故为1。P=Σp_cx_c。H=max(E_i)−min(S_i)，用MaxEquality/MinEquality绑定。

例如方案甲目标(1,2,20,80)，乙(2,0,0,30)，按已批准顺序甲优先；若二者D都为1，才会比较P。这里只演示目标排序，不能为了这个顺序放宽任何硬约束。

## 5. AddCircuit怎样表达“相邻检查等待”

等待不是所有任务两两间隔之和，而是按实际服务时间排序后相邻项之间的间隔。加入虚拟节点0，与每个真实任务节点形成一个单回路；0连接最后和最早任务，真实弧i→j被选表示二者在此回路中相邻，且必须E_i≤S_j。

虚拟节点的弧不施加“最后结束≤最早开始”，所以不会把正常时间顺序变成不可能的时间环。正服务时长与患者互斥共同支持真实任务形成按时间前进的链。

当前源码真实节选：

```java
model.addLessOrEqual(eVars[i], sVars[j]).onlyEnforceIf(zij);
```

再定义sameDay表示前项结束日等于后项开始日，t_ij等于“选中相邻弧且同日”。t为真时w_ij=S_j−E_i，否则为0，W=Σw_ij。真实绑定：

```java
model.addEquality(wij, LinearExpr.newBuilder().add(sVars[j]).addTerm(eVars[i], -1)).onlyEnforceIf(tij);
model.addEquality(wij, 0).onlyEnforceIf(tij.not());
```

两项09:00～09:10与09:30～09:40，W=20分钟、H=40分钟；若后项在次日09:30，则这段跨夜不计同日W，但D与H会反映跨日成本。W包含同日必要间隔，不声称这些等待都可消除。

弧数约O(n²)，无需为每一对候选单独建立等待代价；但整个模型还包含候选变量和冲突团，不能据此说总模型只与任务数有关。新源码也有候补改进目标的另一套链路，本章不混入普通预约W。

## 6. 只有证明上一层最优才能固定它

CpSatOrderSolver按D→P→W→H分层求解。只有该层OPTIMAL，才读取精确整数值并加等式固定，再优化下一层。真实节选：

```java
long optVal = solver.value(objectives[layer]);
built.model.addEquality(objectives[layer], optVal);
```

不能对浮点objectiveValue四舍五入后固定微秒整数。如果D只找到FEASIBLE=2，却可能还有D=1，固定D=2再优化P，会把次优日期数永久锁死。因此FEASIBLE保留完整见证，但停止继续证明后层的字典序最优。

|原生状态|本业务含义|
|---|---|
|OPTIMAL|当前层在当前有限模型中最优已证；不自动等于全部四层都证明|
|FEASIBLE|有完整可行见证，最优未证|
|INFEASIBLE|当前有限模型无解已证；不代表全部连续业务域无解|
|UNKNOWN|无足够结论，可能预算已尽；不能改写为无解|
|MODEL_INVALID等错误|模型/执行异常应明确处理，不能把错误当成“没有预约时间”|

当前实现对部分原生异常状态最终归入UNKNOWN原因，未完整对外暴露每层bound、冲突、已证前缀等全部设计诊断字段；不能为教学虚构这些响应字段。

## 7. 多个候选怎样生成

取出一份包含n个已选候选的解后，对该组添加排除式：

\[
\sum_{c\in selected}x_c\le n-1
\]

下一名重建基础模型，保留所有排除集合，重新从第一目标优化。不能把上一名固定的D/P/W/H等式原样带到下一名，否则可能错误排除目标稍差但合法的第二方案。

每份解独立验证并保留真实安排。目标相同可能有多个安排，不能仅凭目标向量去重。预算中途结束时只报告已有备选；严格Top-K/完整域结论还需检查每轮最优性和第五章的候选完整性。当前报告中domainExhausted及CPSAT_OPTIMAL等名称，也不能单独承担“所有连续时间已搜完”的证明。

## 8. Java优先与CP升级的实际规则

TieredOrderScheduler在DAG剪枝后分析mᵢ、M、候选乘积P、跨任务冲突密度ρ与数量桶slack。P计算饱和截断，超过200000后无需精确相乘，避免溢出；不物化笛卡尔积。

当前复杂条件为P>200000，或P>50000且(ρ≥0.25或存在紧桶)。桶slack利用各任务最小需求估计，负余量可提供当前域不可能的必要证据。阈值是工程策略，不是机构业务规则，也不是任务数固定阈值。

单任务Java直接路径；多任务先有Java贪心见证，普通域尝试有限DFS（常规首段至多约500ms、50000节点），需要时一次升级CP。复杂域主搜索用CP，异常且剩余预算允许时最多一次Java回退。不能递归Java→CP→Java无限续时。

只对UNAVAILABLE、TIMEOUT、QUEUE_FULL等分类故障允许正常降级；协议损坏、错域、非法结果不应被吞成一次成功降级。CP报告无解但同域已有合法Java见证，返回SOLVER_DIVERGENCE，不能选一个自己喜欢的结果掩盖分歧。CP未证最优时还要保留/比较已有Java合法解，不能自动丢掉更好的Java方案。

## 9. 为什么用Linux内的独立JVM

JNI原生崩溃可能直接终止加载它的JVM，Java try/catch无法保证主进程存活。因此父进程负责业务与预算，子JVM负责加载OR-Tools并求解。Docker提供已验证Linux环境；不是每个请求启动一个新Docker，也没有给子进程Docker socket或任意shell执行权限。

实际固定命令由ProcessBuilder参数列表构造：

```java
var pb = new ProcessBuilder(
    javaExecutable, "-Xmx256m", "-cp", solverClasspath, "com.medslot.solver.CpSatSubprocessWorker");
```

子进程没有数据库写入口。父进程保留原候选表，收到选择编号后从自己那份表还原，不接受子进程随意构造资源/时长。当前协议会直接序列化模型task/choice/unit/bucket标识，未见全部重映射为短局部编号的处理，不能照源码注释宣称所有业务UUID均已匿名编号；不含患者姓名、token和完整原始规则，但标识仍需按内部数据保护。

## 10. 二进制协议与故障清理

CpSatWireProtocol帧是4字节magic MSS1、4字节payload长度、payload；格式版本在payload里，当前VERSION=1，单帧上限8MiB。实际是零依赖二进制，不是早期设计的JSON帧。

WireRequest携requestId、有限OrderProblem、K和timeoutMillis；WireResponse带requestId/domainId、workerPid、status、domainExhausted、统计及task→choice选择和目标。微秒/数量使用整数，不经过浮点JSON转换。子进程将System.out转到stderr，仅保留捕获的原stdout发送协议，避免库日志污染帧。

父进程检查请求/域标识、响应解析、候选是否存在以及PID合法。当前PID检查为正且不等于父PID，没有严格比较响应PID必须等于ProcessBuilder启动的那个OS PID；不能把“有PID检查”写成更强绑定保证。

父进程异步排空stderr以免阻塞，响应读放进Future等待。超时或读帧失败尝试强制终止并回收子进程，finally关闭reader executor、减少activeWorkers并归还Semaphore许可。当前许可满立即QUEUE_FULL，没有实现设计建议的“排队2个、等待100ms”队列。

还必须保留预算边界：请求编码/写stdin在响应Future等待之前同步执行；Future.get使用传入remainingMillis，之后还可能等进程退出和清理，不能宣称所有阶段严格共用一个不可超出的墙钟上限。环境变量默认继承父进程再叠加extraEnv，未实现完整白名单净化；帧大小上限也不等于每个解码集合都已在分配前严格限量。当前保护是已实现的部分，不能拿设计要求补全源码事实。

## 11. 独立验证与真实证据

子进程内核抽取方案后调用有限模型IndependentScheduleVerifier；父进程还原后，分级与门面继续校验，门面原始事实Verifier再查冻结规则、当前资源、各主体占用和数量。最后交易锁内重验，三个层次分别防模型输出错误、候选编译遗漏和求解后状态变化。

当前故障测试入口有KILL_SELF、HANG_MS、TRUNCATE_FRAME、WRONG_DOMAIN和FAKE_INFEASIBLE。真实子进程实验与模拟lambda降级单测必须分别报告，不能用模拟崩溃算Linux JNI成功。

[D06记录](../../验证记录/D-M03-06-多约束组合预约与双求解路径验收.md)有双路真实交易、独立1000组小域对照及子进程故障证据；[D04-01记录](../../验证记录/D-M04-01-患者本人预约与承诺结果恢复.md)新增Linux复杂任务单选择第二名并确认，以及oracle-54四格样本诊断。历史Windows原生失败不因Linux通过而消失，也不继续阻塞纯Java和教材。

oracle-54在OR-Tools9.15.6755、Linux amd64、seed40401中，无论日期线性化旧/新写法，presolve=true得到D=2，false得到独立Oracle的D=1。当前保留关闭presolve的工程规避。它支持该样本差异与开关相关，不能直接断定上游普遍缺陷或其他版本均受影响，源码注释的强归因措辞不作为已证事实照搬。

01B另有保留种子40499的5任务×16/32候选对照：DFS平均9.12/24.79ms，CP112.29/228.12ms，样本并未证明CP更快。这些是原实验环境/范围，不能外推通用性能或把内核直接调用耗时当每请求子进程总延迟。本轮没有生成新成绩。

## 12. 如何安全修改与继续学习

新增约束时，先从业务原始事实说明变量和不等式，再核对Java、CP与独立Verifier三者语义；同域用小规模独立笛卡尔积比较合法集合、目标和Top-K并列边界。调整阈值应使用保留数据验证，不在同一批调参样本上宣布普遍收益。

新增目标须明确优先级是否需要负责人确认；不能为了减少超时把硬条件改成罚分。修改进程通信要覆盖截断、未知版本、错域、非法选项、挂起和许可回收，不能只测一条正常响应。

本章实际源码为solver/CpSatOrderSolver、CpSatSubprocessWorker，domain/scheduling/TieredOrderScheduler、CpSatWireProtocol，infrastructure/availability/CpSatSubprocessClient。求解器无新增数据库表或业务写入，成功/失败均不自行承诺预约。按教学规范8.4～8.6静态自查，无外部试讲；下一章汇总独立验证与R2/R3公平评测，明确已证与待补范围。

后续阅读：[第八章：独立验证与算法性能评测](第八章-独立验证与算法性能评测.md)。
