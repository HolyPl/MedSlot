# A 线任务清单 · 方案与执行

## 2026-12-14负责人后续组织修订提示

按功能串行、统一执行者交付，详见AGENTS第9节及项目方案约束书。当前D-M03-01直接必需的原A侧关联能力由方案D在D任务方案区统一设计，执行D按明确派发阶段一并实施，不要求另一软件跨会话确认/联调。本提示不向A派新任务、不修改历史执行证据，也不自动开工全部A-M04-01；开工先核对D方案区和Git在途范围，禁止同一聚合/共享文件并行重建，有冲突由负责人安排唯一执行者接续。安全和业务决策仍按ADR批准状态，组织修订不是写协议批准。

> 2026-12-14 起按[项目方案约束书](../项目方案约束书.md)分区维护。方案 A 决定批次、机制、验收及派发范围，执行 A 依据明确派发的修订实施，只维护执行事实、偏差与证据。优先复用原编号，合并同一目标的相关功能，不按字段或接口单独派单。旧“下一步”仅供核对，不能代替派发。无就绪方案时向方案 A 说明等待项，无需等总协调 Codex 逐批审查。

## 工程、数据库与权威业务

更新：2026-12-09。本文件唯一维护A子任务；必要历史结论见研发日志，不再维护历史副本。A0为父包，S03为第三个子任务，不是CORE编号。各任务中的测试数保留该轮快照；A1-S05后最新全量为62单测+22 PG/HTTP IT通过、10 MQ IT跳过（含B并行增量），不得把历史数字相加。

## 已执行任务

| ID | 具体含义 | 状态与证据 |
|---|---|---|
| A0-S01 | 仓库基线与保护方案 | 准备完成，结论记于研发日志 |
| A0-S02 | 本地增量保护与Git历史接入 | 恢复完成，结论记于研发日志；旧Git阻塞已解除 |
| A0-S03 | Maven父工程、Spring Boot启动与健康检查 | 已验证，[报告](../验证记录/A0-S03-服务启动验证.md)、[技术验证记录](../验证记录/A0-S03-服务启动验证.md)；此编号不代表规格迁移 |
| A0-S04 | Wrapper固定Maven及Java21边界 | 已验证，[报告](../验证记录/A0-S04-构建工具链.md)、[技术验证记录](../验证记录/A0-S04-构建工具链.md) |

## 顺序队列与本轮结果

### A0-S05：现有B/C成果公共接入（VERIFIED，2026-12-09）

输入：B1-S01已有domain源码/JUnit，C1-S01实际校验和交接。无需等B重新实现。

输出：纯Java domain子pom及父模块注册，不执行Boot repackage；合并B/C已有证据到进度/追踪/学习索引，保持局部通过边界。

验收已通过：domain单测11项、整体verify共14项、C独立unittest18项实际运行通过；纯domain无Boot repackage。证据见验证记录/公共接入与数据库基础.md。下一项A0-S06已按顺序授权。

### A0-S06：Docker PostgreSQL与迁移基础（VERIFIED，2026-12-09）

输入：A0-S05；PostgreSQL + Docker已由负责人确认（ADR-010）。不等Redis/MQ/求解器或完整M0。

输出：固定兼容版本的项目专用PG Compose、网络/卷、仅本地暴露可配置端口、安全示例与忽略的本地凭证、驱动/迁移工具、最小实际迁移、真实集成测试入口；不批量建所有业务表，不碰既有WSL库。

设计：登记实际版本、迁移目录/命名、事务和测试入口，A为C分配迁移编号/模块接入点。

验收通过：专用PG17.9 healthy，首次迁移1/重复0，2项真实IT覆盖SQL/事务回滚及错密码，CLI失败退出1；最终公共verify 14单测+2IT通过。设计/命令见项目设计/数据库与迁移基础.md及deploy/README.md，证据见验证记录/公共接入与数据库基础.md。V1扩展，C1-S02分配V2，A1-S01从V3起登记。C可开始真实PG验证；下一项A1-S01可立即开始，未在本轮执行。

### A1-S01：可信身份下同租户机构创建与查询（VERIFIED，2026-12-09）

输入：A0-S06和F01/F18规则。先设计本切片表关系、字段类型、租户键、主外键、唯一约束，再实现迁移/可信认证上下文/创建查询接口及权限。不拿客户端tenant冒充认证，不扩展通用IAM；必要新安全决策明确提出。

验收：真实PG正常写读、非法输入/重复/跨租户/未认证拒绝及失败无非法记录；教学/追踪齐备。

下一项A1-S02，同租户机构名称编辑与版本冲突保护；当前切片不覆盖完整F01/F18。

## A1-S01 当前开工结论（2026-12-09）

已完整读取规范/规格/手册/进度，核对真实Git和源码；S05/S06不重做。A1-S01当前处于授权边界决策阶段：机构=租户，新机构创建者的可信来源尚未定义。具体推荐与备选见[决策011](../架构决策/决策011-机构初始化与首个可信身份.md)，PROPOSED。等待负责人确认机构开通入口，不等待B/C；表/HTTP实现与测试尚未开始，不能报告业务交付。确认后继续同一A1-S01的建模、实现、真实PG/HTTP验证及机构管理教程，不另换编号或批量开展A1。


## A1-S01确认后实际交付

负责人已确认决策011，状态ACCEPTED。V3机构/主体/会话，受控InitializeTenant、identity profile HTTP登录/退出/同租户查询及Spring Security上下文已实现。风险矩阵、数据库联动和边界见项目设计/机构身份与会话.md；IdentityIT三方法在真实PG/HTTP运行通过，覆盖并发重复、冲突不重置、管理员写失败整事务回滚、未认证/伪令牌/跨租户/过期/退出及数据库外键拒绝。真实CLI首次/重复同ID、不同密码退出1，详见验证记录/机构身份与租户边界.md；机构管理业务教程同次交付。此前“等待确认”段落为历史，现无等待B/C或环境阻塞。未提交/推送。

### A1-S02：同租户机构名称编辑与版本冲突保护（VERIFIED，2026-12-09）

输入：A1-S01可信身份、机构表和真实PG入口；可立即开始，不等B/C。目标：授权ADMIN编辑自己机构名称，增加明确版本并以expectedVersion条件更新；拒绝跨租户/未认证/非法名称/旧版本，不扩展通用IAM。验收：真实PG/HTTP成功与拒绝、两请求同版本仅一个成功、失败不改变原名称；同步现有机构管理教程和需求追踪。迁移V4由A登记，实施前核对并行迁移，不能覆盖已执行脚本。本轮已实现并验证，证据见验证记录/机构名称编辑验证.md。

A1-S02实现/验证/教学/文档汇总已闭环：V4版本列、PATCH、事务内管理员/会话重新校验、版本条件更新；IdentityIT增加3方法覆盖HTTP拒绝/并发/回滚与失效身份，基础IT增加旧机构升级验证。当前切片通过，不把整个F01/F18标为完成。无等待B/C或实际环境阻塞，未提交/推送。

### A1-S03：同租户科室创建与查询（VERIFIED，2026-12-09）

输入已就绪。实际交付V5科室表、授权创建/详情/code回查/有界列表；真实PG并发唯一、失败回滚、撤销身份、跨租户与HTTP校验已验证。最终verify退出0，IdentityIT 9项全过；证据[科室验证](../验证记录/科室创建与查询验证.md)，同一机构教程已补完整流程/表联动/限制。实现、验证、教学、汇总门禁通过；不代表完整F01-02或整个A1完成。未提交/推送。

### A0-S07：C1-S03 RabbitMQ公共接入基础（VERIFIED，2026-12-09）

输入已就绪，范围仅RabbitMQ，不批准Job/K4。独立compose.mq.yml、secret初始化/静默加载脚本已实现；已有secret拒绝覆盖、非法端口拒绝、Compose静态校验PASS。Boot管理客户端5.25.0；V6由C维护。

负责人在当前主机手动拉取rabbitmq:4.4.1-alpine并启动medslot-mq-a，反馈pull/up退出0、容器healthy、server_version 4.4.1、127.0.0.1:55672->5672；这些是负责人终端证据，不冒充A执行。A在其后实际核验：Compose项目/网络/卷/镜像/端口/挂载与image digest、server_version 4.4.1、listeners、compose config退出0；用amqp-client5.25.0完成真实AMQP认证、publish confirm和消费回环（AMQP_OK，broker日志记录medslot认证及vhost /授权）；compose stop后up --wait复用命名卷、secret未改写、再次连接成功。未重新初始化密码、未down -v。证据[RabbitMQ公共接入验证](../验证记录/RabbitMQ公共接入验证.md)，操作见[deploy/README](../../deploy/README.md)。

A0-S07环境门禁PASS；不把C1-S03发布故障测试、F15/C4标为通过，C仍须显式运行10项真实MQ IT。公共PG回归上轮退出0（45单测+13 PG/HTTP IT，10 MQ跳过），本轮未改Java/SQL且未重跑。无提交/推送。

### A1-S04：同租户科室名称编辑与版本冲突保护（VERIFIED，2026-12-09）

输入A1-S03与可信写事务；目标仅编辑本机构科室名称，以版本保护陈旧修改，保留code/归属，不扩展启停/资源。实际交付V7给department补version（旧行默认1），Department读写带version；新增PATCH /api/tenants/{tenantId}/departments/{id}，事务内lockAuthority后执行`UPDATE ... WHERE tenant_id=? AND version=? RETURNING`，0行时按是否存在区分404/409。拒绝非法名称/版本、跨租户、未认证/撤销；不推进tenant.version。

验收通过：真实PG/HTTP成功200、旧版本409、并发同版本一胜、越权403、他租户id 404、非法400、撤销401；故障触发器下name/version原样，数据库终态核对；迁移测试验证旧department升级version=1且name/code不变。最终全回归MAVEN_EXIT=0，62单测+19 PG/HTTP IT通过、10 MQ IT跳过（含B并行新增测试，不与此前数字相加）。证据[科室名称编辑验证](../验证记录/科室名称编辑验证.md)，同一机构教程已补编辑流程/表联动/限制。实现、验证、教学、汇总门禁通过；不代表完整F01-02或整个A1完成。未提交/推送。

### A1-S05：同租户检查室基础与科室归属（VERIFIED，2026-12-09）

输入A1-S04科室与可信写事务；目标仅建立检查室基础记录（code、name、所属department），不实现设备兼容、支持项目、排班或可用性。实际交付V8 `exam_room`：tenant_id、department_id、code、name，`(tenant_id,code)`唯一、`(tenant_id,id)`唯一，复合外键`(tenant_id,department_id)→department(tenant_id,id)`保证同租户科室归属；新增嵌套HTTP创建/分页列表/详情/by-code。

验收通过：真实PG/HTTP创建201、重复409、非法400、未认证401、跨租户403、他租户id/未知科室404；两线程同code一胜一冲突；AFTER INSERT故障回滚不增行；退出会话后写拒绝；迁移target=7→V8及复合外键/唯一键终态。最终`process_exit=0`，62单测+22 PG/HTTP IT通过、10 MQ IT跳过（含B并行新增测试，不累计）。证据[检查室基础验证](../验证记录/检查室基础验证.md)，同一机构教程已补检查室流程/归属/限制。实现、验证、教学、汇总门禁通过；F02-04整体仍IN_PROGRESS，不宣称完整资源管理。未提交/推送。

### A1-S06：同租户检查设备基础与设备类型归属（VERIFIED，2026-12-09）

输入A1-S05检查室与可信写事务；目标仅建立检查设备基础记录（code、name、类型/所属科室），不实现能力矩阵、检查项目兼容、排班、容量或可用性。验收：V9迁移（开工前核对当前最大号）、同租户科室复合外键、租户内code唯一、授权创建/查询、跨租户/越权/非法/重复拒绝、失败回滚及真实PG/HTTP终态；同一机构教程当次补充。A1-S05已关闭，可立即开始；C1-S03真实MQ测试由C独立执行，不阻塞本项。

实际交付V9 equipment、typeCode分类、租户内code唯一及科室复合外键；HTTP授权创建/详情/code查询/有界列表。typeCode仅受格式约束的分类编码，不做独立类型目录/能力矩阵。首测预期201实际404；实现后最终verify退出0，IdentityIT14项、数据库迁移5项、Outbox PG4项通过，MQ10项跳过。机构教程已按独立规范整合业务/数据/关键SQL与边界；[证据](../验证记录/检查设备基础验证.md)。实现、验证、学习、文档门禁通过，仅本切片，不代表F02-01整体完成；未提交/推送。

### A1-S07：同租户设备名称与分类编辑的版本冲突保护（VERIFIED，2026-12-09）

输入A1-S06与可信写事务。目标仅编辑设备名称/typeCode，以expectedVersion保护冲突，code/机构/科室不可变，不做能力/停机/排班。验收：真实PG/HTTP成功、陈旧409、并发一胜、权限/撤销拒绝、故障回滚及旧数据升级保留；同一教程同步。可立即开始，不依赖C的发布故障测试；迁移编号实施前由A再次核对。

教学最新入口：[编写规范](../教学文档编写规范.md)、[学习导航](../项目学习/文档导航.md)。以规范当前版本为准：业务/规则/数据库深入，关键实现充分，通用原理适度，验证简明真实；不要求旧版完整面试答案或固定章节。

公共协作记录（不新增业务切片）：已完成C1-S03报告/教材核对与当前进度/追踪/日志汇总。C显式MQ19项PASS、MQ10项无跳过，引用C本轮证据，不代跑测试、不修改C源码；C可据此核对关闭其切片门禁。A下一业务仍A1-S07，未开始。

2026-12-09 C1-S04迁移协调：已扫描全仓实际SQL及文档预留，当前实际最高V9，未发现V10/V11预留；正式将V10唯一分配C1-S04的Inbox/消费失败记录，使用现有db/outbox扫描目录。C负责SQL/源码/真实PG/MQ测试，A不代写；A1-S07尚未分配编号，后续必须避让V10。仅编号登记，不升级F15、不修改pom/Compose、不启动消费实现或重跑测试。结果形成后再按C真实证据汇总公共文档。

A1-S07实际交付：V11设备version、全部读写响应带版本、PATCH名称/分类，事务内授权复核及版本条件更新；code/机构/科室不变。Fail First旧响应缺version；默认全量一次因C并行Inbox MQ类创建失败，未改C源码；显式身份/迁移/既有PG事务回归退出0（15+6+4项），单测78项通过，未纳入MQ/Inbox。证据[设备编辑验证](../验证记录/设备名称与分类编辑验证.md)。教程按规范8.4整合业务/数据/源码SQL/异常与局限，文档汇总齐，切片门禁通过；全仓未筛选回归本次仍有失败记录。无提交/推送。

### A1-S08：同租户检查室名称编辑与版本冲突保护（VERIFIED，2026-12-09）

目标：仅检查室名称编辑，保留code与科室归属，以expectedVersion保护陈旧输入；真实PG/HTTP成功、并发一胜、越权/撤销拒绝、失败回滚及旧数据迁移。依赖A1-S05及现有可信事务已就绪，可立即开始；迁移编号实施前核对，避让C。不同于支持项目/设备兼容，不提前批量实现。

A1-S08实际交付V12、检查室读写version及名称PATCH；不改code/归属。Fail First服务方法缺失编译失败，实施后默认全量退出0，16身份IT+7迁移IT+4既有PG事务IT通过，MQ24项默认跳过；上轮Inbox ClassNotFound未复现。教程按规范8.4已整合场景/旧数据/SQL/并发/授权与局限，设计/追踪/证据齐，切片门禁关闭，完整F02-04仍未完成，无提交推送。

### A1-S09：同租户工作人员基础创建与查询（NOT_STARTED，候选）

目标F01-04最小合成人员档案（机构内唯一code、姓名、科室归属），与登录principal及未来可调度资源身份区分，不包含资质/排班。验收同租户复合外键、授权创建查询、重复/并发/越权/非法拒绝、故障回滚真实PG终态与教程。前置科室/可信事务已就绪，可立即开始，编号开工再核对。

公共协调待办：B3-S06申请OR-Tools兼容性冒烟独立模块，当前尚未接入pom；不混入A1-S08，不据请求认定ADR-004已批准。

2026-12-09 C1-S04公共汇总已合入：已核对C报告及消费设计/教材入口；C于19:31:52显式MQ infra退出0，34项全执行无跳过（当时DB6/Inbox14/store3/publisher10/事务1）。这是C执行证据，非A本轮默认构建的24项跳过结果；A随后新增迁移测试，不能混算计数。合成本地SQL效果保护切片已验证，非正式业务消费者、完整K4或Job；F15完整业务状态不升级。C2-S01未启动。

C1-S04最新补强结论：C已补eventType必须为JSON字符串的校验及负例，19:36:57最终TransactionalInboxRabbitIT 15/15 PASS、退出0/无跳过。此前全量34/34为补强前结果（Inbox14），两次不相加，不声称最终全量35项已运行。A已核对更新报告并完成公共汇总；原34项记录保留为历史证据。

2026-12-09 B3-S06公共构建协调已完成：核对Maven Central发布POM，创建medslot-solver子pom及根模块注册，OR-Tools9.15.6755；模块局部锁protobuf-java4.33.1、jna-platform/jna5.14.0（官方平台POM确认为jna5.14.0）。不改domain/server，不加Boot repackage/Worker，不批准ADR-004。模块README给测试/依赖树命令，A仅XML/文档检查PASS，未代跑B JNI测试或声称兼容性通过；B负责真实依赖解析、JNI与最小模型证据。无提交推送。A1-S08的全量成绩在新增solver注册之前，不能冒充已包含solver模块。

2026-12-09 B3-S06最新协作反馈（B执行，A未代跑）：依赖树退出0，OR-Tools9.15.6755/Protobuf4.33.1/JNA5.14.0符合局部锁定；Java21.0.7编译成功，test退出1。首个contradictoryFiniteModelIsProvenInfeasible在CpSolver.solve原生崩溃，EXCEPTION_ACCESS_VIOLATION 0xc0000005，msvcp140.dll+0x12f58 → abseil_dll.dll+0x85335；B报告系统msvcp140版本14.50.35719.0，尚不能据此断定根因。0项完成，不算PASS。B3-S06保持在研/原生运行阻塞，依赖树正确不代表JNI兼容。停止Windows原生重试，不改宿主；当前不要直接运行含solver测试的全reactor verify，可按任务选择既有非solver模块。B另行整理中文验证记录和手动帮助要求，A后续据实际产物补链接，不编造故障恢复结果。未推进下一A业务。

B3-S06公共汇总已核对落盘：构建注册/solver子pom/README、B真实JNI测试及[验证记录](../验证记录/B3-S06-OR-Tools兼容性与原生冒烟.md)已具备。状态IN_PROGRESS，依赖树/编译PASS、原生solve FAIL（退出1、0项完成），门禁未通过；B独立domain75项PASS，不等于CP-SAT通过。停止Windows原生重试、等待负责人按报告检查环境；不假定缺DLL或擅自修改运行库。B3-S07前置未满足。此前A全量成绩不含新增solver，不直接运行含solver测试的全reactor；未提交/推送。

2026-12-09 C2-S01迁移分配：已扫描实际资源目录（最高V12）与任务/设计预留（无V13/V14），V13唯一分配C2-S01 durable_timer，放既有db/outbox扫描目录。C负责SQL/源码/合成PG测试和教材；A不代写。授权仅timer→Outbox窄范围，不批准完整Job/K5，不依赖真实Hold；A1-S09尚未分配编号，开工避让V13并再次核对。结果落盘后再按真实证据汇总，当前不升级业务状态、不修改pom/Compose，不提交推送。

C2-S01公共汇总（2026-12-09）：A已核对C验证、唯一设计及现有可靠执行教材。C于19:55:57显式PG/MQ infra命令退出0，49/49通过、无失败/错误/跳过（DB7+Inbox15+store3+publisher10+outbox1+timer12+timerMQ1）；这是C运行证据，不是A重跑。V13 durable_timer创建/取消加入业务事务，到期scan短事务将FIRED与Outbox原子提交，FIRED不等于业务完成。仅合成timer/SQL效果，未实现自动Worker、真实Hold释放、Job/Lease/Fencing；持续冲突整批回滚，暂无毒任务隔离，无固定时延/性能或Exactly Once结论。完整F15/C4不升级，决策006整体仍PROPOSED，仅窄timer方案已接受。C2-S02只建议先具体方案与权威写边界对齐，不自动批准完整Job。公共设计/追踪/日志/进度已实际合入，C可核对切片汇总门禁；未改C源码或运行测试，无提交推送。


## 当前模块与新首项 A-M01-01：工作人员身份基础接续

模块1/F01由A负责补齐，NOT_STARTED。接续原A1-S09中工作人员身份创建/查询目标，开工核对现有实现避免重做；不接管D的可调度人员资质/排班。先说明工作人员主体、机构/科室归属和可信管理入口，重大角色权限变更具体确认。

前置：已有身份/机构/科室与PG可用。验收实际PG/HTTP正常、未认证/越权/跨租户、重复/并发、非法归属及回滚；交B真实接口/字段/错误/验证证据。完成后按模块1缺口登记下一个单功能（患者基础/角色分配/启停等），不能仅完成这项就称整个F01完成。

向D交付机构/科室/主体标识和可信Actor边界；已有检查室/设备代码由D模块2接续。根pom/Compose/迁移编号仍由A协调，但业务表设计由所属模块负责人做。

2026-12-11 当前A-M01-01 IN_PROGRESS：真实核对无既有工作人员表/API，接续原A1-S09的身份档案目标。V14__staff_member.sql归A；独立staff_member UUID/tenant/department/code/name，不自动创建principal、角色或人员资源。风险—机制—测试：并发重复用租户内唯一键/双HTTP终态；越权归属用Actor与复合外键/两机构拒绝；失效权限用lockAuthority/旧Actor拒绝；部分失败用事务/插入触发器回滚。未知POST结果按code回查，重复409非回执重放。接口/教学由B核对发布，未齐不关闭完整门禁。

D-M02-01协调：已核对当前V14归A且无其他V15，正式分配V15__equipment_capability.sql（db/migration）给D。D仅新增IdentityService设备能力记录/查询/整组替换方法，复用lockAuthority、jdbc/tx，不改既有方法或Controller/pom/Compose；A本轮新增createStaff/staff/staffByCode/staffList及工作人员记录类型，两者片段分离，后续编号重新核对。工作人员共享键为(tenant_id,id)，D不得拿code/姓名重建身份；没有登录账号关联或可调度状态含义。物理删除/调拨/停用尚未实现，后续生命周期变更须先对齐引用与权威分配校验。

A-M01-01本次收尾：实现已落，真实验证尚未通过，状态IN_PROGRESS（共享编译产物阻塞）。final2及强制重编final3均在应用启动时由IdentityConfiguration.class抛Unresolved compilation problems；未进入工作人员验收成功终态。已尝试更新源码时间戳触发Maven及关闭增量编译参数，未删除共享target/修改IDE。需负责人暂停IDE自动构建及其他会话写共享target，提供独占构建窗口后复验。B交接证据：验证记录/A-M01-01-工作人员身份基础.md，接口尚不应发布可联调，教学/公共汇总待B核验；不得关闭切片门禁。未提交/推送。

### A-M01-02：工作人员名称编辑与版本冲突保护（NOT_STARTED，候选）

目标仅修改合成工作人员姓名，保留code/机构/科室；真实PG旧版本409、并发一胜、授权拒绝、事务回滚及旧数据升级，同次交B证据。先完成A-M01-01真实验证与B文档门禁，再开始，当前不能立即开展。不包含D的资源资质/排班或登录角色变更。

A-M01-01更新（2026-12-11）：A独立新副本排除target/.idea/.git后复验成功（.local-protection忽略目录），a-m01-01-isolated.log记录21:30:43 BUILD SUCCESS/退出0。身份17项含工作人员用例、迁移7项通过；完整运行infra23 PG+server20 PG/HTTP及健康3通过、MQ26跳过，无solver/domain成绩。共享错误桩不再阻塞隔离验证，不需负责人改IDE；旧失败记录保留。工作人员创建/查询实现及适用真实验证通过；状态IMPLEMENTED（验证证据已齐，B接口/教程/公共汇总未完成），完整门禁未关闭。B请据验证记录/A-M01-01-工作人员身份基础.md核对发布staff四路由并更新现有机构教程/设计/追踪，勿混写成完整F01-04或登录账号/资源身份已完成。A-M01-02仍待当前B交付门禁关闭，不自动开展。

2026-12-11 A-M01-02开工：按负责人最新教学节奏，模块教材待B整合，不再以完整教材阻塞子功能。当前姓名编辑新增editStaff与StaffMember.version，风险—机制—测试为陈旧/并发→条件UPDATE→真实HTTP一胜及版本终态；权限撤销/过期→lockAuthority→旧Actor拒绝；部分失败→PG事务→触发器整行回滚；旧数据→默认version1→真实升级保留。仅姓名，不改code/归属，不做账号或人员能力。

D-M02-02协调：确认V16__staff_resource.sql（db/migration）唯一分配D；A-M01-02使用V17__staff_member_version.sql。D新增staffResource/createStaffResource/editStaffResource及记录/私有辅助，A新增editStaff与档案version映射，互不覆盖。D以(tenant_id,staff_id)引用staff_member，科室联查不冗余；已绑定禁止物理删除，未来调拨/停用另行协同。姓名编辑不改变ID/归属或人员资源版本/能力，不给旧账号授权。无共享pom/Compose变动。

A-M01-02修正记录：首轮复用编辑片段时误带入D EquipmentCapabilities重复声明；自动审批拒绝按标记整段删除，未绕过。D随后明确通知已精确移除后方重复片段，A只读核对保留前方D实现和editStaff，改用当前新副本验证。V16/V17按新schema迁移顺序执行，不修改D的staffResource方法。

### A-M01-03：同租户患者基础创建与查询（NOT_STARTED，候选）

目标F01-03合成患者最小身份档案及机构内唯一业务编码，先依据预约必要字段与规格确定表结构；不存真实患者数据，不自动创建登录账号或预约。验收授权/租户隔离、非法/重复/并发与PG回滚终态，给B真实接口/证据。依赖现有可信身份已就绪；待当前切片验收通过可开始，迁移编号实施前再次核对，不自动推进。

A-M01-02后端验收完成（2026-12-11）：V17、StaffMember所有读写version及editStaff名称PATCH，旧数据保留。隔离副本显式排除D在研StaffResourceIT后verify退出0（21:40:29），身份18、迁移8等共45 PG/HTTP及健康3通过，MQ26跳过；完整回归先前D4项404保留，不冒称全仓全绿。证据与B接口差异：验证记录/A-M01-02-工作人员名称编辑.md。状态VERIFIED仅后端切片；B接口/共享文档核对待完成，模块教材按最新节奏后续统一，不标模块1完整交付。下一A-M01-03患者基础创建查询可开始（需先核对真实预约最小字段与迁移预留），不等D设备资源或模块教材；本轮不自动开展。未提交/推送。

A-M01-03开工2026-12-11：只建合成患者最小身份(id/tenant/code/name)，无科室或登录/临床资料，尚不算任务单/预约。risk→机制→测试：跨租户用可信Actor与查询条件/两机构拒绝；重复竞争用机构内唯一键/双HTTP仅一胜；部分失败用PG事务/触发器无新增；撤销过期用lockAuthority/旧Actor拒绝；未知结果按code回查，不提供回执幂等。V19__patient.sql给A，现有未见患者实现，不重复建模。B接真实接口/测试，教材按模块节奏后续整合。

D-M02-03协调：确认V18__room_equipment.sql（db/migration）唯一分配D，A患者用V19。D新增RoomEquipment查询/整组替换及记录，复用权限事务、不改A患者/身份方法；关系可显式配置同租户跨科室，使用房间版本，不产生占用。此登记仅房间设备兼容关系协调，不把分类/名称当替代能力证明。

### A-M01-04：同租户患者姓名编辑与版本冲突保护（NOT_STARTED，候选）

目标仅患者合成姓名编辑，保留code/机构/id，不绑定登录或改临床规则；使用expectedVersion保护陈旧输入。验收真实PG/HTTP成功、同版本并发一胜、越权/撤销过期拒绝、数据库失败整行回滚及旧数据升级保留；交B真实字段/错误/证据。A-M01-03通过后依赖就绪，编号开工再次核对，不自动开展。完整模块教材按最新节奏后续整合，不作为子功能阻塞。

D-M02-04协调2026-12-11：核对A患者V19，当前无V20/V21已有预留，确认V20__exam_item.sql（db/migration）唯一分配D。D新增ExamItem记录/createExamItem/examItem/examItemByCode/examItems/editExamItem及私有映射、独立Controller/IT，复用权限事务，不改A患者/身份方法。机构内唯一code，name/categoryCode/description/version，仅目录，不表示时长或资源规则已实现。后续A新编号重新核对并避让V20。

A-M01-03后端验收完成2026-12-11：V19患者最小档案与可信创建/查询已实现，Fail First201预期/404实际；隔离快照完整运行因D在研RoomEquipmentIT失败保留，A身份19项已PASS。相同副本排除该D测试后verify退出0（21:46:55），51 PG/HTTP+健康3通过，26 MQ跳过，不含domain/solver。状态VERIFIED仅后端切片；接口/设计/追踪由B据验证记录/A-M01-03-患者基础创建与查询.md核对，完整模块教材按节奏后续整合。无提交推送。下一A-M01-04患者姓名版本编辑可立即开始，编号需避让D V20，不在本轮自动开展。

A-M01-04开工2026-12-11：核对V20归D，V21__patient_version.sql分配A，新增editPatient与Patient所有读写version。姓名/版本短事务，id/code/tenant不变；风险—机制—测试：陈旧/竞争→条件UPDATE→双HTTP一胜与PG终态；授权失效→lockAuthority→撤销过期旧Actor拒绝；部分失败→事务→UPDATE故障整行不变；旧数据→默认版本→target20升级保留。无账号/临床字段/预约、缓存、MQ影响；响应未知先GET核对，不提供回执幂等。B核对接口/设计与模块教材，A不代B改聚合文档。

A-M01-04源码就绪节点2026-12-11：editPatient方法及Patient.version响应映射、Controller PATCH、V21均已落，IdentityIT与迁移测试编译依赖已齐；D可从当前源码新建快照，不应沿用仅含新增测试的中间态副本。A最终验证仍进行，源码就绪不等于验收通过。

### A-M01-05：工作人员账号关联与最小角色权限方案（IMPLEMENTED，方案交接；安全决定仍待B落ADR）

目标：核对当前仅ADMIN的principal与工作人员档案边界，提出同租户账号关联/角色可操作范围、创建与失效/会话撤销的具体方案及最小验收矩阵，避免给业务人员默认管理权或复用D资源身份。可立即做设计核对；新增角色授权和账号管理入口涉及安全边界，须先将具体方案交负责人确认，不把设计当已批准或直接编码。依据F01-05/07及决策011，模块1仍有生命周期等缺口。方案确认后才登记实现切片，当前不自动开展。

A-M01-04后端验收完成2026-12-11，状态VERIFIED仅本后端切片：V21患者版本及姓名PATCH，所有Patient读写响应version，id/code/tenant保留。隔离副本未排除业务IT的-pl medslot-server -am -Ppostgres-it verify退出0（21:51:02），60 PG/HTTP+健康3通过、26 MQ跳过；身份20及迁移9项通过，不含domain/solver/显式MQ。D的目录/人员资源/房间设备回归本快照通过，不引用为A开发成果。证据和B接口差异：验证记录/A-M01-04-患者姓名版本编辑.md。B据实际源码更新接口/设计/追踪，完整模块教材按后端模块完成后整合，不宣称完整模块1交付。下一A-M01-05工作人员账号关联与最小角色权限方案可先设计，涉及新增授权须负责人确认具体方案后编码，不自动推进。未提交推送。

A-M01-05方案交付完成2026-12-11（设计完成，安全决定PROPOSED，非实现VERIFIED）：实际核对V3、V14/V17、Actor/authenticate/过滤器及lockAuthority，确认目前所有认证硬编码ROLE_ADMIN，不能仅加新role。完整推荐/表关联/权限矩阵/生命周期/并发与回滚/验证场景/确认项见验证记录/A-M01-05-账号关联与最小权限方案交接.md；本轮无代码/迁移/测试成绩，不改B公共文档或已接受规格。建议负责人一次确认该具体方案，B据此整合ADR与设计，不自行宣布ACCEPTED。

### A-M01-06：同租户检查人员账号创建与安全访问（VERIFIED，后端切片）

前置A-M01-05新增角色/关联与授权边界确认。验收必须同切片完成迁移/旧ADMIN升级、EXAM_STAFF创建与登录/自身查询/退出、真实角色映射且既有管理API默认拒绝、可信staff关联/租户隔离、同staff/username并发唯一、role写失败原子回滚。无角色管理/停用/密码重设接口则不宣称这些已实现。不等D资源或模块教材，但当前不能直接写入新授权；负责人确认方案后可立即开始，仍只执行本切片。

D-M02-05编号协调2026-12-11：扫描实际最高V21、未发现V22/V23预留，V22__exam_item_duration.sql（db/migration）唯一分配D。D仅新增ExamItemDuration/examItemDuration/editExamItemDuration及独立Controller/IT，不改A账号方案或患者方法。时长正int32秒，null表示未配置，不设临床默认/5分钟网格，与exam_item共用version，目录接口不变；这不批准时间网格DEFAULT。后续账号迁移实施前重新核对避让V22，不在方案轮占号。

A-M01-06开工2026-12-11：负责人已明确采用A-M01-05推荐方案，相关窄安全边界接受；本轮只实现检查人员账号创建与安全访问，不开放角色/密码/启停管理。V23__staff_accounts.sql归A（已核对现有最高V22且未见V23预留），角色集合权威、同tenant staff一对一、账号version、staff.active；升级旧ADMIN回填角色并统一撤销旧会话，需重登。A维护认证/身份片段，D既有资源方法不改；新增非ADMIN不会放宽lockAuthority，D所有既有HTTP读写仍要求ADMIN。风险—机制—测试：误授ADMIN→DB角色映射/默认拒绝→检查人员登录但管理读写403及PG无变更；身份越界→复合FK/可信tenant→SQL与HTTP拒绝；重复并发→staff及username唯一→一胜且不改密码；部分失败→角色/主体同事务→角色故障无主体；升级→回填/撤销→真实旧库断言。

A-M01-06安全兼容点：首轮完整回归身份21项（含检查人员账号安全）通过，ExamItemIT.invalidAndUnauthorized及ExamItemDurationIT.isolatedAndRevoked因退出后仍用service.tenant(oldActor,...).key()准备重新登录而Denied。tenant()现在服务层重验有效ADMIN/会话，这是本方案必需保护，不能放松。请D将机构key在退出前保存或用测试fixture JDBC取得，不再拿已失效Actor访问业务查询；A不修改D测试。位置ExamItemIT约110行、ExamItemDurationIT约80行，产品服务读写拒绝已失效身份保持。完整回归失败保留，A随后显式排除这两个旧fixture兼容测试类取独立证据，不宣称全仓通过。

2026-12-12 A-M01-06续验协调：仅适配D两项测试fixture在logout前保存loginTenantKey，替换logout后读取tenant.key的调用，保留401、直接旧Actor拒绝与数据库断言，不改D产品代码。对应ExamItemIT.invalidAndUnauthorized和ExamItemDurationIT.isolatedAndRevoked；这是认证撤销边界变更的公共回归兼容修正，D后续保留新顺序。上轮筛选成功成绩保留，现新隔离副本不排除业务IT复验。

A-M01-06当前2026-12-12：实现已齐，上轮筛选回归退出0（64 PG/HTTP+健康3、26 MQ跳过），账号与迁移验证通过；本轮已将两项旧D测试最小适配为logout前保存key，不改产品权限。新完整回归因PG拒绝连接、Docker Linux引擎管道不存在退出1，状态BLOCKED仅本轮完整验证，未关闭交付门禁。需负责人启动Docker Desktop与原项目PG容器并反馈healthy后续验；不继续新功能、不改全局配置/清库。B接口/文档据验证记录/A-M01-06-检查人员账号与安全访问.md核对，完整回归局限必须保留。

D-M02-06协调：扫描现有最高V23、无V24/V25预留，V24__room_exam_item.sql唯一分配D，房间版本、RoomExamItems查询/替换与独立Controller/IT，保持ADMIN闸门；不改A账号方法。两项旧fixture本轮A已精确修正（logout前保存loginTenantKey），D请读取现状，不再重复删除或放松鉴权。

### A-M01-07：账号状态启停、会话撤销与最后管理员保护（VERIFIED，后端切片）

目标ADMIN按账号version启停，状态/版本/全部会话撤销同事务，最后有效ADMIN不可停用，租户边界/并发仅一胜/回滚与旧Actor拒绝用真实PG验证；不混入staff资源运营状态、角色授予或密码重设。当前需先恢复Docker并关闭A-M01-06完整回归，不能立即开始；迁移编号开工再核对。已接受的账号方案为依据，B提供正式接口文档。

2026-12-12 A-M01-06已恢复完整相关回归：新隔离副本-pl medslot-server -am -Ppostgres-it verify无IT排除，14:25:16 BUILD SUCCESS/退出0，原两个旧fixture已适配，环境阻塞解除。证据a-m01-06-resume.log；后端切片VERIFIED，B接口与模块教材状态独立。按负责人本轮授权依序进入A-M01-07，再做A-OPENAPI-01开发环境自动文档，不重复请求普通可逆许可。

2026-12-12公共所有权紧急对齐：负责人已在A聊天明确授权A接入Swagger覆盖既有接口，本轮A-OPENAPI-01由A单一维护server/pom、IdentityConfiguration文档路径、application配置、OpenApi配置/导出脚本与测试。D-API-01请勿同时修改这三处公共文件；D仅对其业务契约说明与A生成的schema核对补差异，避免重复实现。计划springdoc2.10.1，dev-openapi且非prod才公开文档，默认关闭，不放开业务接口。D-M02-07迁移号核对后V25__staff_qualification.sql预留D（当前最高V24，无现有V25），资质两个集合原子变更；不改A账号方法。

A-M01-07实现及验证完成：无新增迁移，账号状态/version/会话撤销同事务，最后有效ADMIN拒绝停用；14:29:28隔离相关完整回归退出0。新增双ADMIN并发不变量专项在前述通过的产品快照仅更新测试后14:31:04退出0（新副本曾捕获D资质Controller先于方法的中间态编译失败，保留race.log，不改D文件）。状态VERIFIED仅后端切片，B据验证记录/A-M01-07-账号启停与会话撤销.md核对接口。未提交推送，现按同轮授权进入A-OPENAPI-01。

### A-OPENAPI-01：开发环境Swagger与全量既有HTTP OpenAPI（VERIFIED）

负责人本轮明确授权；A接管D已移交springdoc2.10.1草稿（pom/application/openapi/tests），只维护一套。验证开发docs/UI匿名可读而业务401/403、默认及prod文档禁用、所有已实现API映射/鉴权/请求响应/状态与字段约束、自动导出schema到共享contracts供C读。B核对业务语义，D补资源schema差异，不批准业务DEFAULT或扩大公开API。跨聊天协调先被自动审批拒绝，负责人随后明确授权给D发送，已成功通知对齐。

D-M02-08迁移协调2026-12-12：核对当前V25、无V26/V27预留，V26__exam_resource_requirement.sql唯一分配D，A不使用该号或修改D新需求方法。exam_item共用version，设备能力码/数量、人员kind/数量与房间数量配置不等于实际分配，不放松资质/容量/最终事务约束；公共OpenAPI仍由A单一接入，D交新增Schema差异，不同时改pom/application。

A-OPENAPI-01完成2026-12-12，VERIFIED仅文档工程切片。复用D移交草稿，Boot3.5.16/springdoc2.10.1；identity+dev-openapi且非prod公开UI/JSON，其余文档路径专用链denyAll，业务Bearer/ADMIN链不变。旧身份/患者/工作人员/账号/资源等全部32路径55操作，含D资质与资源需求；自动路由覆盖断言。开发profile显式OpenAPI3.0.1保留nullable，密码writeOnly、无sessionHash/hash暴露。contracts/http/接口定义.json已由真实服务自动生成；PG verify中OpenApiIT自动更新，scripts/Export-OpenApi.ps1从在线UTF-8原始JSON导出，未要求负责人手工复制。

验证：openapi-final.log完整相关回归退出0（76 PG/HTTP+健康4，MQ26默认跳过，无solver/domain）；后补元数据/导出/非dev守卫专项多轮分别通过，不累加计数。最终openapi-utf8.log14:43:11退出0（文档2 IT+健康4），验证生产误开开关仍403、dev文档200业务401、32/55映射及中文/nullable、真实PowerShell导出与在线JSON完全一致。无浏览器视觉或公网部署成绩。证据验证记录/A-OPENAPI-01-开发文档与自动导出.md；backend/README与导出脚本提供B/C入口。B继续核对业务409/幂等/到期/SSE及发布状态，不用自动字段表替代业务说明；D只核对资源Schema，不再并行修改公共配置。未提交/推送。

### A-M01-08：账号密码重设与会话撤销（VERIFIED，后端切片）

本机构ADMIN以expectedVersion重设账号密码，BCrypt计算在事务外，正式事务复核授权/目标/版本，密码hash/version及目标所有会话撤销共同提交；不回显密码/hash，不复活旧token。验收真实PG/HTTP权限/越权/非法、同版本并发一胜、旧密码与旧token失效、新密码重登、撤销失败全部回滚及未知结果处理限制。前置账号/角色/状态基础已就绪，可开始，不等待D新资源功能或模块教材。只登记，不在本轮实施；迁移/公共编号开工再核对。
A-OPENAPI-01 D复核差异已修正并导出：staff最多2、需求未配置roomQuantity可空及configured说明、共享聚合版本、Replace两集合必填；14:46:24文档专项退出0。B/C以最新contracts/http/接口定义.json为准，原导出不再代表最终字段状态。

A-M01-08开工2026-12-12：复用V23，无新迁移。新增resetAccountPassword/ResetPassword PUT，仅改密码hash/账号version并同事务撤销会话；身份/code/staff/角色/active不变。风险—机制—测试：重复/并发→expectedVersion→双请求一胜409；未知→查版本且不自动重试/不把409当回执；授权→哈希前校验及正式lockAuthority重核→401/403/跨租户与旧Actor拒绝；部分失败→hash/version/revoke同事务→撤销触发器整行回滚；凭据→BCrypt12/限制/不回显→旧密码失败新密码重登及安全响应。同步OpenAPI并实际导出，不新增B手工HTTP页，B接事实/证据与模块教材。

D-M02-09迁移分配：核对最高V26且无V27/V28预留，V27__exam_occupation_offset.sql唯一给D。四类资源before/after非负int32秒、完整原子替换，未配置与显式0区分，共用exam_item.version，不批准5分钟网格DEFAULT；D不改A密码/认证方法或公共OpenAPI配置，完成Schema后A统一导出。

A-M01-08后端完成2026-12-12，VERIFIED：仅密码hash/version/全部会话撤销同事务，BCrypt事务外、权限正式重核，active/角色/档案不变。Fail First400预期/404实际；首轮D在研测试编译中间态失败保留，D已修正后新隔离快照完整相关回归14:54:42退出0，无业务IT排除：83 PG/HTTP+健康4通过、MQ26跳过；身份24项含密码并发/回滚/停用不复活/自重设失效。真实OpenAPI导出已含新PUT password及D occupation-offsets，联调以生成JSON/Swagger为准，B不另写逐端点手页。证据验证记录/A-M01-08-密码重设与会话撤销.md。无新迁移、未提交推送，模块1仍未完整交付。

### A-M01-09：账号角色集合管理与降权会话撤销（VERIFIED，后端切片）

目标仅当前ADMIN/EXAM_STAFF集合的本租户ADMIN管理，明确staff关联约束、expectedVersion、非空去重角色、最后有效ADMIN保护，角色/版本/全部会话撤销同事务；不开放尚无对象scope的OPERATOR/APPROVER/患者或Agent角色。验收真实PG/HTTP越权/跨租户拒绝、陈旧与并发一胜、双管理员竞争不归零、角色插入/撤销失败整笔回滚、旧token/旧Actor失效。以A-M01-06记录中的负责人确认为依据；B仍须将方案落ADR，具体接口/数据约束开工再核对，不自动推进。

2026-12-12 A-M01-09实现与验证完成，状态VERIFIED仅后端切片。复用V23 `principal_role`，无新迁移；新增 `PUT /api/tenants/{tenantId}/accounts/{id}/roles`，严格请求 `{roles:[...],expectedVersion}`。`replaceAccountRoles` 在 `lockAuthority` 后锁目标principal，拒绝空/重复/未知角色；`EXAM_STAFF` 必须绑定staff；目标为有效ADMIN且移除ADMIN时统计其余有效ADMIN，最后一人409；角色集合、principal.version及目标全部未撤销会话同事务更新，失败整体回滚。响应`StaffAccount`含排序后roles与version；自降权提交后当前token失效；无角色历史/幂等回执，未知结果先GET账号核对。实际测试及边界见[验证记录](../验证记录/A-M01-09-账号角色集合管理与降权会话撤销.md)。OpenAPI已实际导出35路径/59操作，RoleSet schema含roles 1..2、uniqueItems、ADMIN/EXAM_STAFF枚举及必填；B据此更新追踪/设计/进度与C联调入口，完整F01-05/F01-06/F01-07及模块1仍未完成，不宣称完整RBAC或对象范围授权。未提交/推送。

### A-M01-10：检查人员本科室与自身只读范围（VERIFIED，后端切片）

目标只给 EXAM_STAFF 打开最小只读对象范围：可读自己的 `staff_member` 档案和所属 `department`，不能读同科室同事、其他科室、其他租户或管理列表；ADMIN 仍可按租户读取。不开放 D 的资源/房间/设备接口，不开放患者、任务、账号管理或写操作，不改变 ADMIN 的租户全域管理，不建立通用 scope 表。

2026-12-12 实现与验证完成，状态VERIFIED仅后端切片。无新迁移。`IdentityConfiguration` 只对两个 GET 形态放行 `authenticated()`：`/api/tenants/*/departments/*` 与 `/api/tenants/*/departments/*/staff/*`；其余路径继续 `hasRole('ADMIN')`。`IdentityService.departmentForActor` 从服务端 `currentIdentity` 取角色/部门，ADMIN 查本租户任意部门，EXAM_STAFF 仅当路径部门等于自身 `departmentId`；`staff()` 对 EXAM_STAFF 同时校验 `staffId` 与 `departmentId`，ADMIN 仍走 `department()` 管理校验。列表/by-code/创建/编辑仍 ADMIN。`ApiDocumentation` 对这两个 GET 的说明改为 ADMIN/EXAM_STAFF 范围，避免 Swagger 写成“仅 ADMIN”。验收真实PG/HTTP：EXAM_STAFF 本科室/本人200，同事/他科室/他租户/列表/by-code/患者403，ADMIN跨科室200，退出后401；服务层旧Actor与`staffByCode/staffList`拒绝。证据[验证记录](../验证记录/A-M01-10-检查人员本科室与自身只读范围.md)。隔离完整相关回归86 PG/HTTP+健康4、26 MQ跳过，IdentityIT 27/27；无solver/domain/显式MQ。完整F01-06仍未完成：没有资源/患者/任务对象scope，没有OPERATOR/APPROVER，没有ADMIN科室限制；模块1仍未完整交付。未提交/推送。

### A-M01-11：工作人员启停与会话撤销（VERIFIED，后端切片）

目标只做工作人员档案启停：本租户 ADMIN 以 `expectedVersion` 启停 `staff_member.active`，同事务撤销其关联账号全部会话；停用后登录/旧 token 拒绝，启用不复活旧 token；不删除档案/账号/角色/D 资源，不改变 `principal.active`，不做调拨/删除/资质/排班/对象 scope。停用最后有效 ADMIN 的 staff 档案必须 409。

2026-12-12 实现与验证完成，状态VERIFIED仅后端切片。复用 V17 `staff_member.version` 与 V23 `staff_member.active`，无新迁移。新增 `GET/PATCH /api/tenants/{tenantId}/departments/{departmentId}/staff/{id}/status`，PATCH 请求 `{active,expectedVersion}`，响应 `StaffStatus{id,tenantId,departmentId,active,version}`。`setStaffActive` 在 `lockAuthority` 后锁 staff 行与关联 principal 行；停用当前有效 ADMIN 的 staff 时用 `otherEffectiveAdmins` 统计其他有效 ADMIN，最后一人 409；更新 staff.active/version 后，无论启用还是停用都撤销关联账号全部未撤销会话；失败整笔回滚。`ApiDocumentation` 增加 StaffStatus/StaffStatusUpdate 描述与必填。验收真实PG/HTTP：400/401/403/404/409/500、陈旧与并发200/409、停用/启用/同值启用均撤会话、auth_session撤销触发器故障整笔回滚、最后有效ADMIN保护、跨租户/未知对象拒绝。证据[验证记录](../验证记录/A-M01-11-工作人员启停与会话撤销.md)。隔离完整相关回归88 PG/HTTP+健康4、26 MQ跳过，IdentityIT 29/29；OpenAPI实际导出36路径/61操作；无solver/domain/显式MQ。D 的 staff_resource/资质/排班/分配尚未随 staff.active 停用，需后续联合闸门；完整F01-04/模块1仍未交付。未提交/推送。

### A-M01-12：机构停用与恢复的受控本地命令（VERIFIED，后端切片；ADR-012 PROPOSED）

目标闭合 F01-01 的机构启停安全路径：不开放 HTTP 自助停用，使用本地受控命令 `SetTenantActive`，以 `tenant_key + expectedVersion` 条件更新 `tenant.active/version`，停用/恢复都撤销该租户全部会话；停用后登录、旧 token、`currentIdentity`/`lockAuthority` 及权威写被阻断，机构/用户/科室/资源/业务历史不删除。恢复也只能走本地命令，避免租户 ADMIN 自锁后无站内恢复入口。

2026-12-12 实现与验证完成，状态VERIFIED仅后端切片。复用 V3 `tenant.active`、V4 `tenant.version`，无新迁移。`IdentityService.setTenantActive` 无 Actor，按 key/version 原子更新并撤销全部 `auth_session`；`SetTenantActive` 从环境读取 `MEDSLOT_DB_*`、`MEDSLOT_TENANT_KEY/ACTIVE/EXPECTED_VERSION` 与可选 schema，失败退出1且不打印连接串/凭据。真实 PG 测试覆盖停用后登录/旧 token/tenant查询/写事务拒绝、会话清零、机构/管理员/科室保留、恢复后旧 token 仍拒绝、同值恢复推进版本并再次撤会话、陈旧/未知/非法输入。证据[验证记录](../验证记录/A-M01-12-机构停用与会话撤销.md)，方案[ADR-012](../架构决策/决策012-机构停用与恢复.md)仍PROPOSED。最终相关回归89 PG/HTTP+健康4、26 MQ跳过，IdentityIT 30/30；无solver/domain/显式MQ；OpenAPI无新增路径仍36/61。`SetTenantActive` 独立进程已在一次性schema冒烟：首次无tenant退出1并完成迁移，插入合成tenant后停用退出0/active=false/version2，恢复退出0/active=true/version3，陈旧版本退出1，schema已清理；未打印连接串/凭据。停用后未结束预约/任务的处置要等模块4/7。完整F01-01/模块1仍未交付。未提交/推送。

### A-M01-13：登录失败限流与会话清理（VERIFIED，后端切片）

目标补齐认证滥用保护和会话清理：同一 `tenant_key+username` 在 15 分钟窗口内连续失败 5 次后封禁 15 分钟，登录返回 429+`Retry-After`；成功登录清除计数；冻结状态/未知账号/错误密码统一按失败计数，不回显账号存在性。新增本地 `CleanupAuthSessions` 清理过期会话、超过保留期的已撤销会话和陈旧 throttle 行；不做自动调度器、分布式限流或账号级永久锁定。

2026-12-12 实现与验证完成，状态VERIFIED仅后端切片。新增 **V28__login_throttle.sql**，A 分配并占用 V28；D-M02-10 及后续迁移必须避让，使用 V29 起。`login` 先查 `login_throttle` 封禁窗口，失败后用独立事务原子计数（首次1、窗口过期重置、达到5设置 blocked_until），成功登录同事务删除 throttle；`RateLimited` 由登录入口映射为 429+`Retry-After`。`cleanupAuthState(retentionDays)` 删除过期会话、超过保留期的已撤销会话及 1 天前且未处于封禁中的 throttle 行；`CleanupAuthSessions` 本地命令默认保留7天，失败退出1且不打印连接串/凭据。真实 PG/HTTP 覆盖 5 次401后429、封禁中正确密码仍429、解除封禁后成功并清空计数、2次失败后成功重置、4+1次后再次429；清理覆盖过期/旧撤销删除、近期撤销与活跃会话保留、旧throttle删除/未过期封禁保留。CLI 一次性 schema 冒烟：首次迁移 sessions=0，插入3条会话后 sessions=2、剩1；schema已清理、未打印凭据。证据[验证记录](../验证记录/A-M01-13-登录限流与会话清理.md)。隔离完整相关回归 **91 PG/HTTP+健康4、26 MQ跳过**，IdentityIT 32/32；OpenAPI仍36路径/61操作，登录新增429描述；无solver/domain/显式MQ。未实现自动清理调度、IP/租户级全局限流、账号锁定人工解锁、Redis分布式限流；完整F19/模块1仍未交付。未提交/推送。

### A-M01-14：患者账号与本人访问（VERIFIED，后端切片；ADR-013 ACCEPTED）

目标给患者最小登录身份和本人只读范围：同租户一患者至多一个账号，固定 PATIENT 角色，不能同时绑定 staff，也不能通过角色管理提升为 ADMIN/EXAM_STAFF；ADMIN 创建/查询账号，患者用现有登录取得会话，`/auth/me` 返回 patientId，只能读本人 patient（`/patients/me` 与本人 id），不能读列表/by-code、不能改患者或读账号管理。不做患者自助注册、自助找回密码、患者改资料或预约/候补/履约对象访问。

2026-12-12 实现与验证完成，状态VERIFIED仅后端切片，ADR-013 ACCEPTED（负责人要求按推荐方案实施）。V29 增加 `principal.patient_id`、复合外键/唯一、`num_nonnulls(staff_id,patient_id)<=1`，并把 `principal_role` 枚举扩为 ADMIN/EXAM_STAFF/PATIENT；A 占用 V29，D-M02-10 及后续从 V30 起。新增 `POST/GET /api/tenants/{tenantId}/patients/{patientId}/account`、`GET /api/tenants/{tenantId}/patients/me`；`patient()` 对 PATIENT 仅本人，`patientMe` 仅 PATIENT；`Self` 增 patientId；角色管理拒绝目标 patient。真实 PG/HTTP 覆盖创建/重复/错租户、PATIENT 登录/self/本人200/他人403/列表by-code改患者账号403、ADMIN跨患者读取、EXAM_STAFF拒绝、role端提升400、停用撤销会话/重新登录、旧token失效。证据[验证记录](../验证记录/A-M01-14-患者账号与本人访问.md)。隔离完整相关回归 **92 PG/HTTP+健康4、26 MQ跳过**，IdentityIT 33/33；OpenAPI **38路径/64操作**，含 patientMe/account/Self.patientId；无solver/domain/显式MQ。完整F01-03/F01-06/模块1仍未交付；患者预约/候补/履约对象 scope、自助密码/资料、患者列表过滤未做。未提交/推送。

### A-M01-15：患者自助修改密码与会话撤销（VERIFIED，后端切片）

目标让 PATIENT 在已登录、能证明当前密码的前提下修改本人密码，成功后撤销本人全部会话；不提供免当前密码的找回、管理员代改、修改他人密码或改资料。验收当前密码错误/弱密码/新旧相同/缺字段/跨租户/非 PATIENT 拒绝，旧 token 失效，新密码可重登。

2026-12-12 实现与验证完成，状态VERIFIED仅后端切片。无新迁移（沿用 V29 principal/patient 关联）；新增 `PUT /api/tenants/{tenantId}/patients/me/password`，请求 `{currentPassword,newPassword}`，成功 204。服务先校验 PATIENT 身份与当前密码（BCrypt），再在短事务锁 principal 行、复核 hash 未变、更新 password_hash/version、撤销该 principal 全部 auth_session；当前密码错误用 `InvalidCredentials`→401，新旧相同/弱密码/缺字段→400，非 PATIENT/跨租户→403。OpenAPI 新增 PatientPasswordChange（两字段 writeOnly、必填）与 204；ADR-013 增加 A-M01-15 扩展说明。真实 PG/HTTP 覆盖 204、旧 token 401、旧密码登录 401、新密码登录 200、二次修改再撤会话、错误当前密码 401、相同/短/缺字段 400、ADMIN/跨租户 403。证据[验证记录](../验证记录/A-M01-15-患者自助修改密码.md)。隔离完整相关回归 **96 PG/HTTP+健康4、26 MQ跳过**，IdentityIT 34/34；OpenAPI **39路径/65操作**；无solver/domain/显式MQ。未做密码找回/邮件、改资料、登录限流扩展、审计；完整F01-03/F01-07/模块1仍未交付。未提交/推送。

### A-M01-16：认证限流配置化与自动会话清理调度（VERIFIED，后端切片）

目标把固定认证参数变成有界配置，并让会话清理不再只靠人工命令：登录失败上限/窗口/封禁时间、会话保留天数、清理开关与定时间隔均通过配置；identity profile 默认启用单实例 `AuthMaintenance`，按固定延迟清理过期/旧撤销会话和陈旧 throttle；不做分布式调度、租约/Fencing 或完整 Job。

2026-12-12 实现与验证完成，状态VERIFIED仅后端切片。无新迁移。新增 `IdentityService.LoginPolicy`（默认5/900/900，范围1..100、1..86400秒），`IdentityService` 默认构造器保持 CLI 兼容，`IdentityConfiguration` 从 `medslot.auth.login.*` 注入；`application.yml` 增加登录阈值、`session-retention-days`、`cleanup.enabled/initial-delay-ms/fixed-delay-ms` 默认值和环境变量覆盖。新增 `AuthMaintenance`（identity profile，`@Scheduled` fixedDelay，默认初始5分钟/间隔1小时，单实例；失败只记录异常类名并继续下一次）。`AuthMaintenanceTest` 验证委派/失败不杀调度/非法保留期；`LoginPolicyTest` 验证默认值与边界；IdentityIT 用自定义2/60/60策略验证第3次进入RateLimited。最终隔离完整相关回归 **97 PG/HTTP+健康4、26 MQ跳过**，IdentityIT 35/35、server 71 IT、infra 26 PG；公开/单元测试含 AuthMaintenance 3、LoginPolicy 3；OpenAPI仍39/65；无solver/domain/显式MQ。未等待真实定时触发、未做多实例去重/Lease/Fencing、未压测；完整F19/模块1仍未交付。未提交/推送。

### A-M01-17：患者改密失败限流（VERIFIED，后端切片）

目标保护已登录 PATIENT 的当前密码猜测路径：`/patients/me/password` 当前密码连续错误达到共享阈值后封禁，返回 429+`Retry-After`；成功改密或 ADMIN 重设密码清除患者改密计数；登录限流与患者改密限流按 action 分离，互不阻塞。阈值复用 A-M01-16 的可配置 `LoginPolicy`。

2026-12-12 实现与验证完成，状态VERIFIED仅后端切片。新增 **V31__login_throttle_action.sql**：给 `login_throttle` 增加 `action`，主键改为 `(tenant_key,username,action)`，CHECK 限 LOGIN/PATIENT_PASSWORD；A 占用 V31，D 后续从 V32 起。`login` 的查询/计数/成功删除/失败记录全部带 `LOGIN`；`changePatientPassword` 先查患者 `tenant_key+username` 的 `PATIENT_PASSWORD` 封禁窗口，错误当前密码计入该 action，成功改密删除该 action；`resetAccountPassword` 清除目标患者改密 action（不冒充清登录限流）。`RateLimited` 由全局异常处理映射 429+Retry-After；OpenAPI 患者改密增加 429。真实 PG/HTTP 覆盖 5次错误当前密码401、第6次429、封禁中正确密码429、ADMIN停用/启用+重设后计数清零、新密码登录、再次改密204并清计数；登录限流测试仍独立通过。证据[验证记录](../验证记录/A-M01-17-患者改密失败限流.md)。最终隔离完整相关回归 **98 PG/HTTP+健康4、26 MQ跳过**，IdentityIT 36/36、server 72 IT、infra 26 PG；OpenAPI仍39/65（患者改密新增429描述）；无solver/domain/显式MQ。首轮全量曾捕获一次无关 OutboxDeliveryStoreIT 时序失败，专项复验3/3与第二次全量通过，保留真实失败记录。未做找回/邮件/多实例/审计；完整F01-07/F19/模块1仍未交付。未提交/推送。

### A-M01-18：认证安全事件审计（VERIFIED，后端切片）

目标为认证与账号安全操作增加最小可查询审计：记录登录成功/失败、患者改密成功/失败、账号启停、角色变更、患者/工作人员账号创建、管理员密码重设、机构停用/恢复；ADMIN 按租户分页查询；不记录密码、hash、token 或敏感请求体。

2026-12-12 实现与验证完成，状态VERIFIED仅后端切片。新增 **V32__auth_event.sql**，A 占用 V32，D 后续从 V33 起；`auth_event` 含 tenant_id/tenant_key/principal_id/actor_id/event_type/outcome/detail/created_at，`(tenant_id,created_at DESC,id DESC)` 索引，outcome CHECK SUCCESS/FAILURE/DENIED，无密码/token 字段。成功登录、患者改密成功、账号启停、角色变更、患者/工作人员账号创建、管理员密码重设、机构停用/恢复在业务事务内写事件（审计失败则业务回滚）；登录失败/患者改密失败为独立 best-effort 事件，不把 401 变 500。新增 `GET /api/tenants/{tenantId}/auth-events?limit&offset` 仅 ADMIN，倒序分页、无 total；未知 tenant/跨租户/非 ADMIN 拒绝。`AuthLoginFailure` 查询参数曾把 tenant_key/username 反置导致失败事件 tenant_id 为空，已修正并保留真实测试失败；`auth_event` 响应无 password/token 断言。证据[验证记录](../验证记录/A-M01-18-认证安全事件审计.md)。最终隔离完整相关回归 **99 PG/HTTP+健康4、26 MQ跳过**，IdentityIT 37/37、server 73 IT、infra 26 PG；OpenAPI **40路径/66操作**；无solver/domain/显式MQ。未做审计保留/不可篡改/导出/告警、失败事件强一致、限流事件、IP/多实例；完整F18/模块1仍未交付。未提交/推送。

### 2026-12-12 OpenAPI功能归属纠正（负责人明确要求）

此前“D只交Schema差异、A统一逐项接入”的约定被本条替代。A/D各自完成所属接口注解、Schema、错误/授权/版本语义及实际生成测试；A只保留公共依赖、安全开关和导出工具维护。检查发现ApiDocumentation确有按字段/路径集中补全及覆盖声明的旧逻辑，因此现有兼容实现暂保留已验证行为，新功能不再向其中集中添加D业务规则；D可自行迁移自己所属路径补全至独立配置/唯一命名Schema并回归实际输出，无需A逐项代做。不得静默覆盖对方声明，共享生成JSON错开写入。本条记录时点未修改Java、未运行测试；A-M01-09已于同日后续完成并单独验证，见上。

## 2026-12-12任务结束反馈格式

按AGENTS第8节固定五项：业务结果、关键实现、工程文档（文件及实际写入内容）、交付门禁（含真实测试结果）、风险与下一步（含下一ID/任务/验收及等待条件）。不另列重复栏目，不省略验证或手动环境帮助。

### 接续复核与A-M01-19范围重审（2026-12-12）

已核对交接、当前AGENTS、真实IdentityService、V32、ADR-012及a-m01-18-final.log尾部。日志确有17:11:03 BUILD SUCCESS；这是继承证据，未作为本会话重跑。已有角色替换使用权威锁，审计查询按tenant_id过滤，V32无敏感凭据字段；本次抽查不足以宣布09–18全部安全审计通过。

发现：ADR-012明确“尚未确认”，因此受控CLI源码存在不等于该安全协议已接受或F01-01完整验收；不能将其自动批准。A-M01-18成功审计虽置于业务事务，尚缺审计落库失败后的业务回滚实证。认证清理自动触发未验证，Outbox已出现时序失败且不能归为无关通过。模块1仍局部，需求追踪与设计/教材待B按实际实现汇总。交接把独立审计保留/CSV导出列为立即下一步，但交付书F18-10没有给出保留期限；不自行设置删除规则或扩大认证外围工程。

A-M01-19原建议编号保留，不另作他用，状态NOT_STARTED：认证审计保留、筛选与导出，保留删除须先明确策略，V33仅预留、未创建迁移。优先下一切片登记A-M01-20：身份安全闭环复核与审计原子性补强（IN_PROGRESS，仅完成Context）。目标合并验证角色降权/账号与机构状态/密码变更的成功审计、失败回滚与会话终态，补工作人员启停事件遗漏及自动清理真实触发证据；不引入新角色/平台入口/通用审计系统，不改D资源方法。验收真实PG注入auth_event插入失败，业务状态/version/角色/密码及会话全部回滚；权限/跨租户/敏感字段检查与相关回归；OpenAPI按实际变化更新。实施前继续阅读09–18源码/验证记录及完整开发基线，当前尚未写产品代码或新增测试，门禁未通过。模块教材仍由B整合，不将复核摘要当教材。

任务粒度按负责人要求改为完整能力闭环：关联校验、事务、API、失败测试、生成文档和证据同轮完成，不按单字段/单方法拆派；不批量开启不相关业务。

2026-12-12 D-M02-12迁移协调（当前有效）：核对db目录最高V32，V33已被A-M01-19预留，故唯一分配V34__exam_item_dependency.sql给D；覆盖此前“D从V33起”的候选说明。D自行维护依赖/最小间隔迁移、服务、OpenAPI及真实测试，A不写D SQL。V30现有触发器在staff_member.active或department_id实际变化时，同事务推进关联staff_resource.version，符合档案状态与资源版本联动的既有边界；A后续工作人员启停不得绕过或重复推进该资源版本。该核对只确认现有技术契约，不批准尚未建立的调拨接口，不证明求解/预约消费者已消费assignable；本次未重跑V30测试。当前A-M01-20范围不变。

A-M01-20实施2026-12-12：复用V32，无新迁移；风险—机制—测试：审计部分失败→同一JDBC事务→auth_event BEFORE INSERT抛错，比较tenant/principal/roles/staff/session/event整表租户快照；降权/撤销→权威锁与既有版本→角色/状态/改密回归；自动维护→真实Spring Scheduler+独立schema→过期旧会话消失、活会话保留。IdentityAuditAtomicityIT基线真实PG退出1，工作人员启停未抛审计失败，定时测试通过。新增STAFF_STATE_CHANGED与启停同事务，不触碰D资源方法或V30；完整相关回归进行中，尚不标VERIFIED。

D-M02-13编号确认：扫描现有迁移无V35，V34已唯一分配D-M02-12，V35__resource_calendar.sql唯一分配D。D维护资源日历/所属资源版本/Controller/OpenAPI与真实测试；A不使用V35或改D方法，V33仍预留A。人员档案active与V30协议继续适用，不授权以日历配置代替预约冲突校验。

A-M01-20选定补强实现完成：STAFF_STATE_CHANGED已在原启停事务落库；新增真实PG审计故障与真实Spring定时清理2IT。完整相关回归19:38:21退出0，105 PG/HTTP IT+10单测（健康4），MQ26跳过；IdentityIT37/37，infra26实际、server79实际。证据：../验证记录/A-M01-20-身份安全闭环与审计原子性.md。无新HTTP字段/迁移，不覆盖D当前共享JSON。B待整合事件语义/失败原子性/模块教材；不宣布模块1或全部身份安全完整交付。测试清理上下文补丁专项复验进行中。

### A-M01-21：自助凭据写入授权重验与并发安全闭环（NOT_STARTED）

源码复核发现患者自助改密会话在hash计算前检查，事务中只重核旧hash；下一项统一处理事务内租户/账号/会话有效性重验、与管理员撤销/机构停用/密码重设的并发边界，以及患者改密/账号创建审计失败回滚。验收真实PG受控竞争和数据库终态、旧token拒绝与原密码/版本/会话回滚、相关HTTP/授权回归；不新增找回密码系统，不放宽患者scope。依赖现有身份库已就绪，可立即开始。此项风险未被A-M01-20的六类写入测试覆盖，不声称已经修复；本轮按范围结束，不自动开展。

A-M01-20最终状态：VERIFIED仅本轮审计/维护补强切片；测试清理专项退出0、2IT通过，不与完整105IT相加。B交接事实已落验证记录，模块教学未宣称完成。后续A-M01-21必须优先修复已记录的事务授权重验风险。

### A-M01-21扩大范围：账号管理与会话安全收尾（IN_PROGRESS）

负责人要求停止过细拆分。本轮合并自助凭据事务授权重验、管理员全部账号分页查询（含患者关联）、退出审计、患者改密/两类账号创建/退出审计失败回滚与真实锁竞争验证；不再按接口另开任务。规格F01-01..07逐项收尾盘点，找回密码/轮换/通用ACL不作为规格外必建项目；尚不存在的预约/候补对象scope随正式对象实现，不能伪造完整模块通过。无新迁移，不占D编号；先用隔离快照复现已知授权缺口，再恢复最终代码验证。新增测试在IdentityAuditAtomicityIT，账号目录复用租户与ADMIN闸门。需验证数据库hash/version/session/audit终态，不只HTTP成功。

2026-12-12负责人在本轮明确确认ADR-012推荐本地命令方案，已更新状态ACCEPTED及确认边界：无租户ADMIN HTTP自停用、撤销全租户会话；未来未结束预约处置随模块4/7接入，不伪造当前已完成。替代旧记录中该ADR未批准的当前结论，历史测试范围不变。

2026-12-12 D-M02-14协调：核对当前最高V35且无V36，唯一分配V36__resource_safety.sql给D（文件名可按实际语义调整，编号V36不变），A不使用。真实源码搜索未发现正式incident/reservation/Hold/Confirm权威服务，因此当前没有可复用事故/既有预约影响接口；D仅提供资源安全状态/维护窗口与未来预约事务可调用的权威校验闸门，不假造既有承诺扫描或恢复完成。闸门应在调用方同一JDBC事务和已定义锁序下校验当前租户、生命周期、维护/开放时间与版本，不能只返回事务外布尔或缓存结论。实际API/锁序由D提供交接，正式A预约接入时重验。共享JSON目前A仍未写入，A-M01-21完整回归final2进行中，最终统一导出会包含D13日历；D14若新增源码落盘早于导出将按最新源码另跑文档专项，不能混称本轮业务回归已测D14。

### A-M04-01：合法Plan驱动的多资源预约承诺闭环（NOT_STARTED，下一主线）

不再新增模块1认证外围微任务。本任务整体包含合法固定Plan/摘要输入、患者与所有资源占用、短事务原子Hold、确认/过期回收、幂等回执、配额/授权/版本/冲突复核及真实PG竞争/失败回滚；不以接入自动求解作为交易前置，也不把固定fixture称完整调度交付。任务内先对齐ADR-002与资源锁/时间/配额契约，核心方案仍PROPOSED必须负责人确认后正式写入，不单独拆成若干编程微任务。D-M02-14需交同一权威事务可调用的资源安全闸门、锁序/生命周期/版本/维护与容量契约；当前无正式事故/预约服务，不伪造上游就绪。可立即做具体方案/契约核对；正式实现等待方案确认与必需资源契约，教学按模块4集中整合，当前功能测试与证据不延期。

A-M01-21本轮扩大收尾已实测：账号安全分页、患者改密事务内tenant/principal/session重验、退出同事务审计、患者/工作人员账号创建与患者改密审计故障回滚；完整新副本final2于19:51:12退出0，113 PG/HTTP IT+10单测、MQ26跳过，IdentityIT37/37与新增安全类5/5。red证明原授权缺口；首次完整副本受红测旧class增量复用影响失败，已以全新无target副本排除，不隐瞒。证据../验证记录/A-M01-21-账号管理与会话安全收尾.md，含F01七项源码盘点与真正跨模块剩余项。ADR-012负责人本轮确认ACCEPTED。最新共享OpenAPI待文档专项完成后发布，教学交B集中整合；不另开模块1外围小任务。当前账号身份基础可向后续模块交接，完整F01跨模块场景及模块教材未宣称验收通过。

A-M01-21最终状态：VERIFIED（本轮账号管理/会话安全收尾后端范围），共享OpenAPI已真实导出46路径74操作，最新文档5IT通过。D14在研路由随当前源码生成存在，未纳入此前113项业务回归，不宣称可联调验收。模块1基础实现进入B模块教材/设计与C真实联调交接；未来对象scope/未结束任务处置仍保留跨模块验收，下一主线A-M04-01，不再继续认证外围微任务。ADR-012已接受；ADR-002仍待确认。当前无环境阻塞，正式预约写入需D14权威资源闸门/锁序与提交方案批准。

迁移编号维护纠正：V33仅历史预留、从未创建/执行；当前已存在更高迁移，取消V33未来落库预留，A-M01-19若恢复需按当时最高版本重新分配，避免Flyway默认禁止out-of-order。不填补旧号、不改任何已执行迁移。D14已交服务闸门草稿withAssignableResources及同源JdbcTemplate回调/锁序，真实PG验收仍由D完成；A-M04-01正式接入前需复核其最终能力/版本/失败契约，不能因源码存在视作依赖已验收。
2026-12-12必要配套补充：当前业务缺少就会出具体错误的小功能，可随批直接实现；复用已有机制、最小完整方案、必要验证、达标即停。错误→机制→验证→停止条件并入现有范围记录，不单独扩平台或另开微任务；轻量不降安全/一致性。详见交付书范围准入2.1。

2026-12-12 D-M02-15公共协调：实际迁移最高V36，任务单未见V37/V38预留，唯一分配V37__exam_resource_policy.sql给D。D维护合法组合与显式单向替代配置、项目共享version、Controller/Schema/真实PG测试，不改A身份/事务方法。内部withLegalResourceCombination需与D14同源短事务闸门衔接，验证当前需求/能力/资质/兼容、显式替代方向和对象/资源版本；替代不能凭名称推断、反向或传递推断。该分配不批准规格外平台，不代表正式预约占用/配额/幂等已接入，也不升级C1状态。共享JSON目前A无写入或导出进程，D可在最终源码/文档实测后自行导出并保留A既有路由。此次仅迁移登记，无源码/SQL变更、无新测试或提交推送。

2026-12-13 D-M02-16编号与A消费需求：实际最高V37，未见V38/V39占用，唯一分配V38__exam_order_rule_snapshot.sql给D（实际语义文件名可调整，编号不变）。本次不代写D SQL，不批准尚未决策的生效/失效安全政策。

A-M04-01必需数据契约（字段语义需求，最终Java类型由D按实际设计交接）：orderId/tenantId/patientId、创建授权主体与时间、不可变itemId/examItemId、ruleRef/ruleDigest、源项目版本、快照格式版本与精确规则内容；任务单及条目可预约性须有服务端可校验事实，不能由请求体传入active=true建立权限。依赖闭包需要明确同一任务单内如何引用具体前置item（尤其同项目重复项），不能仅凭项目code猜测完成关系；无需扩展临床字段或通用开单系统。规则snapshot应包含时长、各类占用偏移、依赖/间隔及D15合法资源策略的稳定标识，不能让稳定ruleRef实际读取可变草稿内容。

期望事务入口语义：在调用方已有同源JDBC短事务内，按可信Actor+tenant/order/item集合+expected规则引用/digest读取并锁定必要权威事实，返回可供D15/D14及A占用/配额/回执写入使用的校验结果；不能在内层独立提交、将计算跨网络包进事务或暴露任意SQL入口。最终方法名/异常/锁序请D提供；A再据真实签名接入，不能把本条当正式K2冻结。

重要未决生效边界：应分别明确“发布配置时间”“规则生效时间按哪个业务时刻判断（开单、Hold还是服务开始）”“后继发布是否使旧任务/Plan失效”“旧引用是否允许存量履行”。不可同时默认‘不可变旧规则一直有效’和‘只能用当前最新版本’。当前项目草稿变更与发布规则必须分离；新规则未发布/未生效不能穿透正式提交，历史内容需可读取。未来生效计划、撤回/过期/存量策略若本轮无已接受决策依据，先给具体安全方案请求负责人确认，不由A本次协调自动批准。快照不能绕过当前资源停用/维护、能力资质及硬约束重验，也不能声称已接正式预约。

A当前无共享JSON写入/导出进程；D可在真实生成验证后自行发布并保留既有路由。本轮仅登记输入/边界需求与编号，未运行测试、未实现A预约或修改D源码。

2026-12-13 D-M02-17公共协调：实际迁移最高V38，未见V39/V40占用，唯一分配V39__booking_resource_configuration.sql给本批（D可调整描述名，编号不变）。只分配此号，若需额外迁移开写前再领取，不预占连续编号。A当前无共享JSON写入/导出进程。

A消费最小定义：预约规则需明确IANA业务时区、可预约日期边界、提前期单位与比较基准、取消/改约截止相对服务开始时刻、候补资格/邀请期限与顺序；显式未配置与0/禁止必须区分，不自行设置临床或公平政策默认。固定规则纳入不可变发布快照与digest，参数校验、历史保留、生效遵循ADR014；当前资源安全仍实时重验。未授权政策选择或ADR005缓冲语义单独请求负责人确认，不由编号协调批准。

资源容量契约：独占/固定容量/简化消耗分别定义稳定资源或容量单元ID、数量单位、配置version、所属租户与资源；不建任意动态容量曲线。配额需稳定bucket标识、业务日/时区、总量与预留量，明确预留是总量子集还是额外额度，以及有权转换的主体/条件；禁止隐式无限额度、按名称合并或未配置当无限可用。物理容量与每日次数配额是两种限制，不能互相替代。规则/配置变更不得直接重置已使用计数、删除正式占用或让存量使用凭空消失。

所有权：D负责配置/快照/版本读取与事务校验契约；A负责Hold/Confirm中同事务的占用/配额扣减与流水、释放/回收、授权转换、幂等/并发/回滚，后续实际usage由A履约模块负责。D不先建立第二套余额/扣减/预约状态；A正式实现时再对齐同源事务、锁序与版本接口。具体预留转换/消耗释放政策仍需遵循规格或负责人确认，当前协调不是新政策授权。本轮无源码/SQL变更，无新测试或提交推送。
