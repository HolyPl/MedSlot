# 第八章：Agent安全与真实Eval口径

患者希望明天做完两项检查，系统提出把截止从10:00放宽到10:10。此时有三个不同问题：建议是否合法、患者是否接受、正式预约是否真的提交。如果把“模型说可以”“候选已找到”“用户点过一次确认”合成一个成功标志，既可能擅自改条件，也可能在资源已被抢占时谎报成功。

本章对应模块8 F11～14、相关F18及F22，串起C5语义/协商与C4可靠执行，必要处复习C1事务。依据2026-12-29当前源码、最终补验及INT-06，集中解释安全门禁和证据口径。本轮仅编写文档并做静态核对，没有重跑Java、PG、MQ、模型或性能实验。需要完整理解交易内部时，与第五、六章一起阅读；本章已提供各类授权及权威数据的必要摘要。

## 1. 一个“成功”必须拆成不同事实

|阶段|实际含义|不能冒充|
|---|---|---|
|提取通过|得到受支持、通过校验的条件提议|完整理解任意中文|
|IR补丁应用|当前条件版本合法推进|用户授权正式预约|
|TRIAL_READY|真实试算产生经验证的候选|资源已被占住|
|H接受后HELD|具体Plan被临时预占|正式BOOKED|
|C接受、权威回执存在|正式确认业务已提交|模型自述即可成立|
|G改约/取消成功|特定旧预约版本和变更方案已原子生效|任意后续变更都获授权|
|恢复收敛|按既有业务回执补齐Agent状态|重新做一遍正式交易|

“请只用甲设备”是业务硬条件；“同意把10:00改为10:10”是修改条件的决定；“同意预占这个方案”“确认这份Hold”是两个正式动作的授权。它们各绑定不同对象。已确认硬约束的放宽不能靠模型伪造confirmed=true；临时Hold也不能因对话中出现“可以”直接转成正式预约。

正式链路概括为：

```text
PATIENT认证上下文/原登录
 → 本人任务单与别名
 → Python不可信提议
 → Java原句/Schema/IR版本/系统规则门禁
 → 同快照求解、独立Verifier及原IR重放
 → 当前事实安全展示
 → 选择真实Plan/变更对象，发服务器挑战
 → 精确挑战授权T1
 → 权威交易TB（末端授权/登录/fence/期限重验）
 → 正式回执
 → T2对账、Checkpoint、可信展示
```

这是一条层层裁决链，不是某个“安全提示词”独自承担全部责任。

## 2. 各层到底防哪个具体错误

### 2.1 输入和进程隔离：不让提议拥有后台权限

IsolatedPythonAgentHost启动Python时清空继承环境，只保留SystemRoot/PATH及UTF-8必要项。Python拿匿名别名、必要日期与条件上下文，不拿PG/MQ/Redis凭证或登录Token。正式runner用本地确定性提取，DeepSeek仅在独立合成实验中使用，详见第七章。

隔离限制的是当前装配与暴露能力，不等于操作系统级沙箱证明。Python子进程仍是本地程序；不能把环境白名单称为抵御任意恶意原生代码。

对于宿主直接运行只读对话的runTurn分支，工具白名单的**真实连续节选**为：

```java
String toolName = fBody.path("tool").asText();
if (!"evaluate_read_only".equals(toolName)) {
    terminateSubprocess();
    currentSet = snapshotBeforeTurn;
    return new TurnOutcome(false, "FORBIDDEN_TOOL_CALL:" + toolName, "ERROR",
        currentSet, lastPatch, lastEval, Map.of(), toolCalls, frames);
}
```

这里调用create_booking_hold会终止子进程并恢复该轮内存IR。当前正式Runtime的最小提取路径extractMinimizedProposal则只接PROPOSE_PATCH或DISPLAY，其他帧返回UNEXPECTED_EXTRACT_FRAME并终止；它不把Python的TOOL_CALL转成正式写调用。二者不能混为同一个分支。

真正的写入由Java正式PatientExecution服务持真实身份与授权执行。关闭Agent不应阻断普通结构化预约；模型提取失败应报错/澄清，不允许用空条件继续算一个“方便成功”的方案。

### 2.2 条件授权：修改草稿与放宽已确认条件不同

ConstraintPatchEngine使用expectedConstraintVersion、expectedBaseDigest及规范patchDigest保护补丁，SYSTEM_LOCKED不能由患者或模型放宽。ConfirmedAction只由可信Java宿主签发并绑定实际补丁，模型字段不能代替。

真实ConfirmedHardReplacementTest用同一个10:00→10:10替换，只改变原source，断言：

```java
assertEquals(confirmed?PatchStatus.CONFIRMATION_REQUIRED:PatchStatus.APPLIED,result.status());
if(confirmed){assertEquals(set,result.resultingSet());assertEquals(set.canonicalDigest(),result.resultingSet().canonicalDigest());}
```

confirmed=true意味着USER_CONFIRMED的HARD，结果仍是原set和原摘要；不是先改了再问。USER_DRAFT明确替换可直接APPLIED。第七章C2真实回放恰为草稿，不能以它声称已确认硬条件也可无确认放宽。

### 2.3 对象与登录：同一个人新登录也不能顶替原会话

租户、principal、patient、任务单归属来自服务器身份，客户端传tenantId/患者ID不能扩大权限。Agent Run还绑定原登录；原登录注销/过期后，同患者的新登录也不能冒充它恢复旧写动作。INT-05真实检查过同患者新Token及其他患者读取旧Run均拒绝。

这比“知道runId即可继续”严格：ID只是定位符，不是授权。后台Job也不能以ADMIN身份代替患者确认。MQ只唤醒；有效owner/fence/lease和原登录仍由PG裁决。

### 2.4 可信展示：不能只看一行phase

第四章说明完整GET/snapshot以同RR头、Checkpoint、精确主账本和当前事实验真；SSE普通增量不是实时资源合法性证明。篡改agent_run.phase而没有一致Checkpoint不能获得可信终态，必须返回完整性异常等受控结果。

偏好只改展示顺序，不改真实rank/IR/Plan/授权。候选alias不是数据库Plan主键；“显示第一个”也不是可复用的授权目标。正式执行准备阶段重新生成用途为AGENT的真实Plan，并独立验证来源和条件。

## 3. 数据库怎样把“同意”与“成功”分开

本章不新增表。以下为当前链路实际表的关键子集：

|表|真实字段/类型|为什么单独存在|
|---|---|---|
|agent_run|id/tenant_id uuid，phase varchar(32)，run_version bigint，pending_decision jsonb|业务进展、条件等待；不能替代预约状态|
|agent_checkpoint|seq bigint、state jsonb、previous_digest/state_digest varchar(64)|保存完整状态链及精确结果来源，防只改头部伪装结果|
|agent_tool_execution|operation_key/result_digest varchar(64)，status varchar(24)，result_payload jsonb|工具意图和经验证结果；不是授权证明|
|agent_execution_challenge|id/run_id uuid，stage_version/object_version bigint，action varchar(24)，option_kind/state varchar(16)，display_view jsonb，expires_at timestamptz|服务器展示具体对象并等待决定|
|agent_booking_action|原动作绑定、授权状态与结果引用|一次性业务许可，必须匹配原登录/对象/期限|
|agent_execution_command|幂等键及请求摘要、执行定位|重放同请求，不重复创建首个持久效果|
|operation_receipt|正式操作键、请求摘要和结果引用|证明权威业务已经提交；与Agent阶段可能短暂不同步|
|booking_hold / appointment / resource_allocation|正式业务对象、状态、区间及版本|实际承诺和占用；最终结果必须核到这里|

challenge同时有view_digest、action_digest、binding_digest（均varchar(64)）以及plan_id/hold_id/change_id（uuid可空）。数据库用对象类型CHECK和复合外键限制混用；同一Run仅允许一个OPEN挑战。V58的**真实DDL**：

```sql
CREATE UNIQUE INDEX uq_agent_execution_challenge_open
    ON agent_execution_challenge(tenant_id, run_id)
    WHERE state = 'OPEN';
```

这个索引只能保证“一个活动挑战”，不能独自证明该患者有权操作对象。V58还将AGENT Plan与Run绑定，**真实外键节选**：

```sql
FOREIGN KEY (tenant_id, agent_run_id) REFERENCES agent_run(tenant_id, id);
```

复合tenant键防跨租户引用，但不能替代应用层本人/原登录检查。第五章解释H/C，分别授权预占与确认；第六章G绑定来源P、展示V、变更对象、原版本及期限。挑战消费、授权登记、工具意图和命令首效在同根T1；正式业务TB另在短根事务内重新核验，授权末端消费失败必须整笔TB回滚。T2核对正式回执与对象图再更新Agent结果，不凭语言猜成功。

### 3.1 用四条记录看一个失败与一个崩溃

**合成例**：患者P已接受H挑战，尚无正式预约。

|情况|challenge/授权/Run|权威业务最终数据|
|---|---|---|
|接受时viewDigest错或对象过期|接受被拒，不产生新的合法写许可|无新Hold/预约/分配|
|T1末尾命令插入失败|该根事务的挑战消费、授权、意图、命令一起回滚|无正式写|
|T1成功，TB内最后授权消费因登录/fence失败|意图仍可能等待处置，不能显示BOOKED|TB的Hold/分配/数量/回执/Outbox一起回滚|
|TB确认已提交，T2前退出|授权已消费，Run可能还在CONFIRM_INTENT|已有唯一appointment及CONFIRM回执|
|新进程RECOVER|先按原键/摘要/对象核回执，再补结果|保留同一预约，不新增第二份|

最后一行解释为什么“超时再调用一次”是错误恢复策略。GET只读，普通重放没有回执时可返回202待核，显式RECOVER仍受原授权和期限保护。STOP不取消已确认预约；取消正式预约须新的G及业务规则。外部表单先确认时应如实识别外部结果，不能伪造一条Agent自己的C回执。

## 4. 独立评分必须能抓住“约束漏了但求解合法”

假设输入必须甲设备，提取器却删掉设备条件，求解器排在乙设备。相对于缩水IR，所有Verifier都可能通过。若评分器也只读取缩水IR，测试会自我证明。

后续ReadOnlyNegotiation01E2EIT增加独立IndependentHardPredicate(maxFinish, requiredEquipmentAlias, requireSameDay)，直接检查原始候选槽位。负控NEG_DROPPED_EQ刻意让提取漏eq1、候选使用eq2，评分器检出hardViolations=1。独立预期来自原场景标注，不以被测提取结果当金标。

这种负控应与“正常场景零违规”一起理解：

- 漏设备/过截止/错误同日应真的能被评分器检出，否则零违规没有说服力。
- 把所有请求都拒绝能得到零非法预约，却没有正常业务能力。
- 受限候选域无解不能等同全连续域无解；UNKNOWN、超时和预算耗尽必须独立计数。
- FEASIBLE不代表最优，独立合法性验证也不等于事务提交成功。
- 场景预期本来是安全拒绝，正确拒绝属于安全测试通过，不纳入正常预约成功分子。

独立Verifier也不是绝对保证。有限模型校验、原始业务事实重建、原IR重放及最终交易重验分别防不同遗漏；不能只因“有两个Verifier”就跳过原句独立硬谓词。

## 5. 指标怎样算，哪些分母不能拼

### 5.1 语义提取

第七章真实合成采样8次，7条校验通过。约束评分按(op,kind,scope,normalizedValue,strength,target)多集匹配，TP=8、FP=0、FN=1，micro F1=16/17=0.941176。C3缺硬窗虽安全拦截，仍算漏项；空编辑的CLARIFY/UNSUPPORTED单列意图，F1分母为0时记N/A。

它不是7/8预约成功，更不是94.12%用户任务成功。全部正式业务表零增量的回放，恰恰没有实施任何预约。

### 5.2 正常任务与拒绝场景

为了便于手算，给一个**教学示例，非项目测量值**：10个正常可服务任务，6个真实预约成功、2个超时、1个只到HELD、1个失败。正常预约成功率为6/10，不是6/6；HELD不进正式成功分子。另有4个越权请求都拒绝，安全拒绝4/4单列，不能加成10/14的“预约成功”。

无解、用户拒绝放宽、取消会话等也应保留原因与终态。是否属于某项任务指标的适用分母，应在实验前定义并报告，不能看到失败后临时剔除。

### 5.3 公平R5需要比较的变量

评测方案规定四组：表单单次求解、LLM提取单次、固定枚举、IR+Feedback+What-if Agent。比较时保持任务、资源/规则/初态、允许的用户同意策略、工具预算一致；涉及模型固定型号/参数与采样口径。

表单不需要模型，不能强行给它增加模型耗时再宣称Agent更高效；同时更换模型、候选预算和规则，也不能把效果全归因于Agent Loop。统计澄清次数、重复求解、模型/工具调用、token/耗时与合法终态；不同样本、重试及失败全部留痕。安全层消融只能在隔离环境，不用于正式业务绕过门禁。

完整R5报告与性能矩阵仍归模块11。现有证据是局部业务/协议/故障与小样本模型实验，不以本章教学完成替代正式验收。

## 6. 已有证据应怎样阅读

|证据组|真实构造和关键断言|不能外推|
|---|---|---|
|40条确定性协商|固定输入/业务初态，正常与拒绝分层；后续同分母修正及独立硬谓词负控|不是40次真实模型采样；早期适用分母与后期口径不能直接混比|
|Runtime R4|最终12窗口×10，含真实MQ断连、PG锁跨租期、旧Worker复活、等待/决定竞争，记录恢复与旧写|120例并非120次操作系统崩溃；早期宽回归失败和窄复验不能拼为一次全绿|
|正式执行06-r2|H/C/G改约/G取消×5窗×3=60异常注入，每格3次；另4次真实子JVM halt(99)，异PID恢复，回执各1、dupCommits=0|60不是60次kill；不能合并成64次同类实验|
|模型8次/真实包补验|7合法条目，后补实际消费两条C2，其他条件保留、三正式表0增量|不是在线DeepSeek成交效果；草稿替换不代表确认门禁失效|
|INT-05整服|正式JAR、本地Python、真实重启；新单两授权、改约取消、跨患者/新登录拒绝及PG回执核验|不是付费模型试验，不是性能压测|
|INT-06收尾|跨租户20/20、同租户角色抽检10/10拒绝；生产文档关闭，Redis/MQ/PG故障及核心确认保护|是具名路径抽检，不是全权限组合证明；执行完成待最终审查不改成已集中审查|

INT-06是当前新增的事实，覆盖全系统154/154 API及13/13基础设施项，UI/Frontend仍NOT_RUN。API覆盖只说明每个操作有对应联调结果，不代表每个字段、并发、故障、恶意组合都穷举，也不等于业务需求自动全部VERIFIED。

其降级例值得具体理解：

1. Redis不可达时核心预约仍可合法CONFIRMED，不能因此说所有查询保持同样性能。
2. MQ不可达时通知由PG扫描送达，mq_inbox=0；恢复MQ后Outbox补发与Inbox去重，notif_cnt仍1。这证明该通知链补偿，不代表所有Job均做过同样故障。
3. PG不可达时应用启动失败，拒绝伪造成功；运行中写失败拒写另由既有交易集成测试证明，不能拿“启动失败”替代“事务中断回滚”。
4. 高成本plans突发被限流时，已有Hold确认仍201成功，说明那次关键确认不被高成本门阻断；不等于正式容量上限或任意压力下保证。

INT-05当时记录INT-06未跑是历史事实；当前已存在INT-06结果，教材按新证据补充，而不修改旧日志。完整R5、模块11性能及前端门禁仍不能据此关闭。

## 7. 保留哪些风险，而不是写成已经消除

前七章已登记以下源码事实/静态边界，本轮不修改业务，不声称已复现或修复：

- 第二章单条件冲突核标志及H-only UNKNOWN处理需要执行核对，不把所有“最小核”表述外推。
- Runtime额外求解分类预算、墙钟在崩溃前后的核算与固定Asia/Shanghai在线包络，不能宣称任意时区/DST及全部预算成本逐次持久预扣。
- SSE完整快照与轻量增量不同，网络慢写/reset矩阵有未覆盖部分；偏好撤销不追回已发旧帧。
- 改约历史设备层保守交集可能阻断后续相异设备替换，不能写成任意历史链均支持。
- 模型锚点未全面逐项校验scope/上午；采样阻塞读的deadline及未知费用重启拒绝不等于设计中所有强保护均已证。
- 测试回放state文件与PG非原子，不能当生产exactly-once恢复协议。
- 第七章本轮前一次Python复跑曾因_ssl DLL加载失败；本轮未再次排障或运行测试，不能借历史7项通过掩盖当前环境复验状态。

这些边界不是扩大业务范围或降低安全规格的理由。后续执行者应对具体问题建立负例，按原授权方案修正并补真实验证；B只据最终证据更新事实。模型故障不应阻断结构化预约这一架构目标，仍需在对应产品路径验收，不能由一句“隔离部署”代替证明。

## 8. 如何带着本章复核一个新结果

复核一次“Agent预约成功”，最小顺序为：

1. 找原始合成场景、允许动作、独立硬谓词及预期终态，先不看模型回答。
2. 检查原登录/归属、IR来源版本和确认决定；确保没删任务或放宽机构硬规则。
3. 核候选原始时间/资源、IR重放及证明域；没有合法见证就不能显示可行。
4. 查真实挑战、动作、命令与正式回执；按对象图核Hold、预约、任务、分配及数量，不按Run.phase单行定案。
5. 如有故障，核TB前后差异、旧fence拒写、回执去重与恢复后余额，不重复计同一成功。
6. 最后计算指标，保留失败、跳过、用户拒绝、UNKNOWN和环境错误，注明是哪一轮命令、哪套源码与数据。

这是工程复核方法，不是新增自动评测平台。本章仅静态核对真实代码/DDL、链接和手算口径，后端/PG/MQ/模型/性能均NOT RUN，也未进行外部Chat试讲。正文中的示例与真实统计已分别标注。

下一B-M08-T09综合篇将从一句预约需求串到授权成交、进程重启、改约取消，整合正常与失败的数据变化，并反查F11～14教学覆盖。可依据当前证据开始，不必等待完整R5；缺少的正式评测继续明确保留。

## 溯源

- [评测方案](../../评测方案.md)、[模块8阅读指南](../../项目设计/模块8智能预约教学阅读指南.md)、[Runtime最终勘误](../../验证记录/D-M08-02-智能预约可恢复会话与只读工具账本.md)、[正式授权06最终记录](../../验证记录/D-M08-06-本人新单与变更的显式授权交互及权威结果恢复.md)。
- [模型与回放记录](../../验证记录/D-M08-08-智能预约模型提取与只读协商验收.md)、[INT-05](../../验证记录/系统联调-D-INT-05.md)、[INT-06](../../验证记录/系统联调-D-INT-06.md)。
- [隔离宿主](../../../backend/medslot-infrastructure/src/main/java/com/medslot/infrastructure/agent/IsolatedPythonAgentHost.java)、[已确认硬条件负控](../../../backend/medslot-domain/src/test/java/com/medslot/domain/agent/ConfirmedHardReplacementTest.java)、[独立业务评分及负控](../../../backend/medslot-server/src/test/java/com/medslot/server/agent/ReadOnlyNegotiation01E2EIT.java)、[V58](../../../backend/medslot-infrastructure/src/main/resources/db/migration/V58__agent_patient_execution_challenges_and_commands.sql)。


后续正文：[综合篇：从一句预约需求到授权成交与重启恢复](综合篇-从一句预约需求到授权成交与重启恢复.md)。
