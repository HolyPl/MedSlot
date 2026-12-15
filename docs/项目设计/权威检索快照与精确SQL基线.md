# 权威检索快照与精确SQL基线

**当前修订 r4，2026-12-14，方案D，阶段III §9.1～9.7整批可执行。** 直接进入[§9](#phase3)，§1～8保留阶段I/II设计与原授权边界。

修订 r2，2026-12-14，方案D。批次D-M03-01，模块3/F04-01～12的精确查询前置、C2；M2。状态：**部分可执行**，不是已实现设计或集中审查通过。派发以D任务清单方案区为准。r2按负责人最新指令改为功能串行统一实施，保留r1独立算法及验收；不覆盖模块2已实现设计或旧B0-S01提案。本文件为该批唯一实施设计，后续快照读契约在此演进，不另造K1副本。

## 1. 已核对基线与业务结果

模块2现状见[唯一设计](医疗资源与检查规则.md)和[D17原证据](../验证记录/D-M02-17-模块2配置收尾与交易交接.md)。本轮查看实际V35～V39、IdentityService、ResourcePolicySupport、ExamOrderSupport、BookingResourceSupport、ResourceConfiguration和旧availability域算法。D17原日志final2为11迁移IT、109 server IT中1项文档失败；http-consumption专项9通过。沿用原报告112业务IT、修复后8文档IT及13单测口径，本轮未重新执行业务测试，不将该证据变成全模块/C1/集中审查结论。

当前已有真实配置、不可变任务条目/规则、稳定unit和quota bucket定义。正式allocation、患者预约冲突、库存/配额余额和actual usage未见正式源码/迁移；A-M04-01仍是计划，不能自动把物理资源初始AVAILABLE、initialQuantity或零行配置解释为空闲/余额。B已于12月14日整合模块2六章和整合篇，不再将教材缺失当本批阻塞；实际交易/履约/事故及ADR005仍是具名未验项。

贯穿算例：同租户患者一单两项检查，各需明确合法设备/技师/房间，房间有两个容量unit，项目含准备/清理/患者偏移。运营管理员请求未来两小时的候选域。即使日历都开放，缺实际占用/库存源也只能得到“配置允许起点域及UNKNOWN原因”，不能返回可预约时段或生成Plan/Hold。A事实源未来就绪后在同一读快照计算空闲，再由C1写事务重新裁决。

### 本批终态和停止点

1. 真实PG批量读得到一致、可解释、不可变的配置快照。
2. 精确SQL算出开放减休息/维护，再经冻结规则偏移、合法组合及容量unit编译的**配置候选域**；与旧Java参考算法差分。
3. 一个ADMIN只读查询入口，明确缺源、预算和完整性，实际生成OpenAPI并验证权限/PG/回滚/并发读一致性。
4. A权威事实接入范围保持待解锁；独立范围通过即结束本批可执行范围，不能假称整个F04/C2完成，也不继续加管理点。

不做Redis/Bitmap/Caffeine/SingleFlight、CP-SAT、Plan保存/选择、C1写入、候补/恢复、Outbox新消费者或库存/配额账本。不批准ADR002/003/004/005，不解决或掩盖旧OR-Tools原生失败。缓存下一阶段才在同语义SQL基线上设计。

## 2. 范围和文件所有权

执行D可在infrastructure增加availability只读仓储/快照/精确查询包，在server增加availability查询Controller/独立OpenAPI，在domain/availability复用及必要扩展旧算法与独立时间Verifier；新增相应测试、原始证据和任务执行区。不得重生成已有目录、迁移、算法和C4代码。

IdentityService属于共享文件，仅允许新增D-owned只读快照入口，复用现有可信Actor/currentIdentity/requireAdmin；不能调用orderAuthority、ExamOrderSupport.read（含FOR UPDATE）或withOrderBookingConfiguration作为读取算法，不授权无关登录/会话/角色重构；当前功能直接必需的身份接入缺口由方案D明确派发后同一执行者处理，不因旧A归属等待。如需要复用D15合法性算法，允许将D-owned匹配/完整组合验证提取为纯函数，管理写入与读侧共用；必须回归ResourcePolicyIT，不能另建简化“类型相同即合法”算法。

推荐infrastructure单向依赖domain以调用参考算法/公共领域类型；当前pom未有此依赖。此项必要普通构建依赖已纳入r2，由执行D核对在途变更后最小接入，不等执行A代写。若不新增依赖可用已有模块边界的等价组织，但不得复制算法；改变跨模块权威职责交方案D确认。

当前独立阶段不预分配迁移编号、不新增业务表。用PG已有tstzrange/range_agg精确运算。若EXPLAIN显示必要局部索引，执行D提出查询计划/行数证据，执行D核对实际最大号及A/D清单预留，在执行区登记唯一编号后创建；不能改V35～V39已交付SQL。

## 3. 请求、结果和安全契约

可执行入口为 POST /api/tenants/{tenantId}/resource-search，只读计算，无持久化副作用。复用现有ADMIN安全链，不新增角色/放开患者路径。患者版请求暂不派发，必须由本功能统一方案补齐患者对象授权和权威事实读入口，不能借资源查询扩大患者数据可见范围。

请求必填orderId、expectedRevision、完整itemId/ruleRef/ruleDigest集合、windowStart/windowEnd；可选逐item的设备/人员指定集合和allowedSubstitutions显式许可集合（默认空，无用户许可不采用替代）；指定必须属于本单冻结策略的合法组合/定向替代。未知字段400。身份/租户只取可信Actor和路径匹配，患者ID从服务端order读取，不接受请求患者ID/角色/active/余额。

window为患者可到场的绝对UTC半开区间，服务和患者完整占用均须包含在内；设备/房间准备清理可越出此区间，必须扩大实际读取范围。拒绝空/倒置、精度超微秒、跨度超过7×24小时的请求400。此168小时是查询技术预算，不是机构开放日期规则。每单最多20项；不允许删检查绕过上限，超限400要求缩小合法请求或调整经方案批准的预算，不切成多份成功预约。

结果语义固定如下，具体DTO命名可由执行方选择：

| 字段 | 语义 |
|---|---|
| snapshotId/asOf | 随机只读快照关联ID、数据库读快照时间，无持久化成功回执含义 |
| scope/order/ref与sourceVersions | 租户、订单/修订、精确发布引用、父资源/人员档案/配额定义版本；绝不输出token/sessionHash |
| coverage | r1固定CONFIGURATION_ONLY；不是AUTHORITY_COMPLETE |
| sourceCoverage | CONFIGURATION、ALLOCATIONS、PATIENT_BLOCKS、ACTUAL_USAGE、STOCK_BALANCE、QUOTA_BALANCE分别READY/MISSING/UNSUPPORTED，附范围 |
| configurationCandidates | 按item、原组合ID、显式替代集合、父资源与unit映射列出的配置起点闭区间；不是availableSlots |
| configurationOutcome | NONEMPTY/EMPTY/INCOMPLETE，仅对配置域判断 |
| status/reasons | r1始终UNKNOWN，原因包括AUTHORITY_SOURCE_NOT_READY、MISSING_POLICY、MISSING_QUOTA_DEFINITION、BUDGET_EXHAUSTED等 |
| completeWithinRequest/limitations | 是否完整枚举本次配置域、精确被限制的维度/已检查规模；与权威事实覆盖独立 |

200含UNKNOWN是成功完成只读诊断而非预约成功；400输入非法、401未认证、403越权/跨租户、404同租户订单/条目未知、409修订或发布引用陈旧、503真实DB/必要读取失败。业务配置缺失不当空闲；单个资源确无OPEN记录为该资源配置不可安排，仍不能据此宣称全部业务INFEASIBLE。严禁因缺表SQLException被catch成空集合或READY；不允许客户端传sourceCoverage。

即使配置域EMPTY，r1仍返回UNKNOWN及配置结果，不发布全局无解。未来完整空闲结果的AVAILABLE/NO_AVAILABILITY仅由本功能统一方案修订解锁，且限定本次请求域，不能等价为全局调度有解/无解。该诊断结果不得传给C1当Plan。

## 4. 数据读取与一致性

### 4.1 同一连接短只读快照

单次显式REPEATABLE READ、READ ONLY事务，不加租户/资源FOR UPDATE，不在事务中枚举组合或调用网络。事务入口禁止加入已有写事务或静默降为READ COMMITTED；先建立连接级隔离/只读，再在相同DataSource绑定连接中读A现有授权和订单。若新增D-owned callback入口，应拒绝已有活动事务，由该入口独占建立快照；不得另起DataSource悄悄读取部分数据。

第一批查询核验可信Actor对应的会话、机构、principal和ADMIN角色，并固定数据库transaction_timestamp为asOf；之后每一批查询同连接同快照。机构/角色撤销后**新读事务**必须拒绝；已经建立的只读MVCC快照不承诺撤销追溯终止，不得复用为正式授权。C1提交仍按锁内当前身份重验。这是局部只读一致性方案，不替ADR002写入协议定案。

按顺序：可信范围→订单及最新完整修订/不可变item/绑定/具体前置→当前生效的精确快照→资源/资格/支持/兼容→unit/日历/维护→消耗定义/相关日配额定义→将来A事实（当前不接）→结束读事务→纯算法与序列化。

从冻结payload读取需求、时长、偏移、依赖、组合/定向替代、bookingPolicy/consumableNeeds；禁止用当前草稿替换。源项目draft version与发布sourceVersion不相等是合法状态，不能因此判发布引用陈旧；只有最新生效发布引用/订单修订变更才触发409。格式1缺预约政策或格式2政策null明确MISSING_POLICY，不自动补0/无限。

同快照批量读取现有equipment、staff_member/staff_resource及各资格表、room_exam_item/room_equipment、resource_capacity_unit、resource_calendar/window、resource_maintenance、consumable_resource、resource_quota_bucket。人员active和资源AVAILABLE必须同时满足；RECOVERY_PENDING也不能新分配。实际资格/兼容/运营状态为当前快照事实，与冻结机构需求分开。

禁止逐组合调用现有管理getter形成N+1及独立事务。按收集的UUID集合绑定typed uuid[]/ANY或固定SQL临时CTE，不拼接用户SQL。以父资源共享version覆盖日历/维护/能力/容量变更，同时记录staff_member.version、staff_resource.version及bucket.version；snapshotId/内容摘要不能冒充全局资源版本或未来Redis一致性token。无当前事务日期版本时标缺口，不编造版本号0。

### 4.2 批量区间SQL设计参考（非迁移/实现）

按tenant和父资源集合，读取所有与扩展范围相交的窗口，条件为starts_at < readEnd AND ends_at > readStart，不仅按local_date取当日，避免遗漏跨日准备与维护。OPEN、BREAK、maintenance分别聚合；全无OPEN按空配置域处理。range_agg相邻段合并。

    open_set := COALESCE(range_agg(tstzrange(starts_at,ends_at,'[)'))
                         FILTER(WHERE window_kind='OPEN'), '{}'::tstzmultirange)
    blocked_set := union(同父资源BREAK聚合, 同父资源维护聚合)
    configuration_windows := unnest(open_set - blocked_set)

真实表连接为calendar (tenant_id,id) JOIN window (tenant_id,calendar_id)，按tenant/kind/resource_id分组；maintenance独立聚合后连接，避免窗口×维护笛卡尔重复扫描。SQL使用参数限定资源集合与读范围；输出UTC端点。父资源非AVAILABLE/人员inactive则域为空；每个unit继承同父配置域，但未来计划/实际冲突必须按unit独立扣除，不能按父粗暴抹去其他容量单元的合法空闲。

需要实际空闲时，A allocation只取权威有效状态；过期时间到但尚未权威回收的Hold仍阻塞，不由D用expires_at <= asOf自行删除。实际未结束usage至少保守阻塞其unit到本次读上界（从真实startedAt起），包含查询前开始的usage；计划和实际不能相互覆盖，计划按时结束不能消除仍开放usage。具体A状态→阻塞映射由本功能权威事实实现提供，当前无映射不得激活适配器。

### 4.3 同功能共享数据面（r2统一实施契约；逻辑来源未交付部分暂不可执行）

| 数据与提供方 | 所需同快照字段/完整性 | 当前与解锁条件 |
|---|---|---|
| D配置 | tenant/order/item/revision、ref/digest/format、父资源版本与能力资质、unitId、精确日历/偏移、消耗需求 | 现有，r1可做 |
| A计划占用/患者冲突 | allocationId、unitId或patientId、task/hold引用、精确[start,end)、有效状态、覆盖请求及偏移扩展范围、变化版本 | A-M04-01提供正式来源/有效状态映射、读实现及PG竞争证据后修订解锁；完整查询零行方可READY_EMPTY |
| A实际usage | unitId/task、实际startedAt/endedAt(nullable)、状态、范围版本，开放usage覆盖未来读取上界 | A履约正式事实读产物；不能因当前无usage表推断全部未使用 |
| A消耗库存 | consumableId/quantityUnit、总供给及reserved/consumed或权威available、聚合版本与负值拒绝规则 | 初始initialQuantity不是余额；须正式流水聚合/事务余额和同快照读证据 |
| A quota余额与通道资格 | bucketId/businessDate/zone、general/reserved已预留/已承诺/已消耗/可用及版本、允许使用通道的服务端事实 | D bucket配置version不等于usage version；转换/释放遵守A与负责人决策，不把两通道相加供普通请求使用 |
| A授权/版本事件 | 同连接可信身份验证、患者对象scope、占用/余额/usage版本如何随写入事务推进及影响日期 | 由方案D统一设计、执行D按本功能关联阶段实现；新患者HTTP与缓存前置暂未派发 |

提供者必须接受D持有的同一只读JDBC连接，不通过HTTP另读当作同一快照。若最终只能跨源，需双方另提一致性/过期语义并确认，不能用相同asOf标签掩盖混读。覆盖需同时含tenant、患者、unit/bucket集合、区间、是否完整及source version；超时/缺页/未知状态为MISSING或UNSUPPORTED，不为空闲。

当前独立阶段不冻结尚未设计的权威表名/余额扣减协议。来源闭环按§7由方案D补详细设计并派发同一执行者，不等A会话；未设计或未真实交付前仍只能表达不就绪。合成源只验证数学，不能升级为生产READY或真实集成。

## 5. 核心算法、预算与复用

时间精度为微秒，不引入待确认的5分钟格点。服务时长d，类型偏移before=b、after=a，unit配置可用段[l,r)转换为服务起点闭区间[l+b,r-d-a]；低端大于高端丢弃，恰好相等是一个合法起点，不能塞入禁止空区间的TimeInterval丢掉。患者完整占用为[s-b_patient,s+d+a_patient)，与服务都须包含请求窗口；每种resource使用自己的偏移。状态和配额业务日均以冻结policy.zoneId下服务开始归属，不按UTC午夜错误切日。

按策略原组合→用户显式许可的定向替代集合→完整合法性复核→每个选定物理资源选一个稳定unit的笛卡尔映射展开。保留原组合ID、全部替代四元组和unit映射，不能按名称推断、反向/传递替代，不能每条替代独立合法就跳过联合复核。数量需求需要不同物理资源时仍遵循D15，不私自把一个父资源的两个unit算成两个不同房间/设备。

    load detached consistent configuration
    for item in full immutable item set:
      validate current published binding and required frozen fields
      enumerate policy + explicitly permitted replacements in stable order
      recheck frozen quantities/capability matching/current qualifications/compatibility
      enumerate allowed unit choices with budget
      obtain normalized configuration windows for each unit
      shift each window into closed service-start domains
      intersect all unit domains with patient/service bounds,
                published date slices, [asOf+minLead, asOf+maxLead]
      attach required quota definitions for each parent/consumable and service business day
      missing quota definition => diagnostic, no availability assertion
      verify representative endpoints and expose configuration domains
    mark UNKNOWN with each missing A source; never produce a Plan

旧ExactAvailability复用为Java区间差集参考，OffsetAvailability.StartRange及交集复用；Common/Combination/PatientCombination按实际数据适配复用。D15能力槽与独立物理设备的增广匹配复用，不退化为贪心计数。SingleExamTimeVerifier目前患者占用仅service时段，必须在本批必要扩展患者偏移或增加独立TIME校验适配，保持与生成算法独立：检查真实端点覆盖/冲突，不能把findStarts结果本身当正确性证明。纯时间验证不等于授权、余额或新承诺可用性验证。

起点域按每个配置时区的本地日期切片，首末日包含；日期边界转换为真实Instant，DST日不是固定24小时，重复小时保留不同Instant。微秒离散的日期上界为次日本地00:00对应Instant减1微秒。资源读取必须有halo：最早start减最大before，最晚start加d+最大after；完整单项占用超过D14现有31天限制则明确UNSUPPORTED_INTERVAL_SPAN，不截断后继续声称完整。

工程预算（可配置的技术限制，不是业务规则）：请求20项/168小时；配置枚举最多2000种“组合+替代+unit映射”、选取unit总数最多20000、区间行最多200000、累计输出起点域最多50000、响应预算8MiB；SQL statement_timeout 3秒、只读事务5秒、事务外计算5秒。循环及组合展开时检查计数和截止时间，不等全部展开才判超限；超出响应预算先收缩已返回前缀并显式标限制，不能序列化无限结果。row limit用limit+1探测，不静默截断。预算到界停止并记INCOMPLETE/UNKNOWN及具体维度，不能删任务或改硬约束获取结果。稳定枚举顺序为itemId、组合ID、替代四元组、unitId；排序须所有路径一致，不假设Java UUID序等同PG UUID序。

单资源n窗口排序差集O(n log n)，规范化后双指针差集/交集线性；k资源一组合O(Σn log n+Σn)，组合展开最坏指数，用上述枚举/时间预算封顶，返回已检查域及未完整原因。SQL查询数按表组和有界分批增长，不能按组合数线性增加；资格/兼容先批量读，算法在事务外运行。

## 6. 验收矩阵与证据

执行者先建Fail First，再实现，真实PG17/HTTP随机schema，固定合成seed=20261214；纯算法测试与生产事实源状态分开。不得在本轮填入任何已通过数字。

| 场景 | 必须观察的断言 |
|---|---|
| 无A表/未就绪适配器、配置全开放 | 200 UNKNOWN，MISSING各权威源，configurationCandidates可有域但没有availableSlots/Plan/成功预约字段；无写入 |
| 显式空OPEN、缺policy、缺bucket | 配置EMPTY或缺失原因准确，均不当无限；业务NO_SOLUTION不得出现 |
| 单项30分、设备前5后10、患者前10后5；设备开放与患者窗口均09:00～10:00 | 设备起点域09:05～09:20，患者起点域09:10～09:25，最终交集09:10～09:20（端点均含）；精确一个起点也保留；不得只验证服务时间 |
| OPEN相邻合并、BREAK/维护重叠和相邻边界 | SQL差集与Java参考逐端点一致；中间1微秒缺口不能提供跨缺口连续服务；跨日halo不能漏维护 |
| DST23/25小时、非UTC业务日及非整分钟 | 实际UTC端点及本地业务日正确，两个重复小时不合并为一个Instant；无5分钟舍入 |
| 多能力设备反例、非法房间/资质撤销、联合替代、STAFF停用 | 不同物理槽匹配完整；非法组合不出配置域，不能只交不同类型资源交集 |
| 容量unit1/2、当前父版本 | 两个unit配置域可相同但ID不同；未来只阻塞unit1的事实不得抹除unit2；当前r1仍UNKNOWN |
| RR并发读屏障 | T1第一次快照读后暂停，T2修改日历/资格并提交，T1后续读全部旧一致版本；T3新请求全部新版本。不接受一半新一半旧；另证在只读事务写探针必失败 |
| 草稿变更/新发布/订单刷新 | 草稿不穿透精确发布；新请求陈旧refs或revision409；已建立旧只读快照只能诊断，不能作为正式提交授权 |
| 权限/租户/输入预算/SQL失败 | 患者403、跨租户403、同租户未知404、非法400；SQL连接/timeout等失败503，无catch-empty；预算截止UNKNOWN且标明限制 |
| SQL批量及预算 | 固定表组查询计数不随2000组合成N+1；EXPLAIN ANALYZE BUFFERS记录开销；数据超过row limit显式INCOMPLETE |
| 独立差分 | seed下至少1000组小规模精确整数秒/微秒例，SQL对Exact/Offset参考及独立端点覆盖一致；注入患者偏移错误能被独立Verifier拒绝 |

未来A联合断言（等待解锁，不作为r1已验）：同快照READY空事实与MISSING可区分；有效Hold跨asOf不能由读侧自行释放；仅unit1被占时unit2仍可候选；开放usage阻塞服务，即便旧计划已结束；余额0/普通0预留>0无普通授权仍不可用；账本版本变化与事实同事务可见；读取后停机/其他患者抢占最终被A权威事务拒绝；患者隐私不跨scope；原约排除仅由A给经授权的具体allocation集合，不由请求传exclude预约ID。

R2只记录本阶段同语义SQL/Java的正确性、查询数、扫描行和实验延迟，无承诺QPS/P99阈值，无Redis收益结论。大规模吞吐和缓存比较归后续阶段。保留源码范围、实际命令/退出码、环境、seed、预算及FAIL/NOT RUN；D17相关ResourcePolicy/Calendar/Safety/Order/BookingResource、迁移与新文档测试按影响回归，旧domain availability测试全跑。不需要MQ/OR-Tools。

## 7. 同功能串行实施与解锁（r2替代r1人员等待）

负责人已授权：当前功能直接依赖的原A侧能力由方案D统一设计、执行D一并实现和真实集成，不要求另一个软件通话、确认或另行联调。§4.3的提供方是逻辑数据面，不是人员等待。旧条款与本节冲突时本节优先；不能把组织变更解释成缺失事实已经存在或ADR已经批准。

| 同批关联阶段 | 当前派发 | 单一执行者结果与停止点 |
|---|---|---|
| I 配置快照/精确SQL | 立即可执行 | 执行r2保留的§2～6独立算法、ADMIN诊断和真实测试；缺来源仍UNKNOWN。必要普通依赖/索引登记自行处理 |
| II 当前检索必需的权威事实闭环 | 待方案D补详细设计，尚未派发实现 | 方案D设计allocation/患者占用/usage、库存/配额余额及版本的具体表、合法生产者、生命周期/原子性/授权/幂等/故障断言；执行D一并完成真实读写生产者和集成，不能只造空表或READY外壳，不等A会话 |
| III 完整可用性集成 | 随II真实闭环后修订解锁 | 同一执行者同快照读取全部来源，跑§6原联合断言和写读竞争；通过后才允许相应来源READY和限定域实际可用结果 |

阶段II只补当前功能必要的业务最小闭环，不自动实现整个模块4/6或全部A线，不建立平行预约/库存账本。共享数据和现有A侧实现先复用，接管前核对A/D任务记录、工作区及在途修改；如已有另一执行者修改同一聚合/文件，请负责人安排唯一执行者接续，不依赖软件互通，也不得覆盖并行成果。

正式确认/回收、已消耗库存及授权转换等核心安全语义不能由读取方猜测。ADR002/003/005等未决事项仍由负责人确认；阶段II需要时由方案D提供具体提案，不因本次组织授权自动批准。阶段I继续，不因此全局停工。

身份、状态、范围、版本及同连接读契约仍按§4.3，改为同一功能内约定。未真实落地来源仍MISSING，只有生产读写闭环和原联合测试通过才能READY；患者HTTP也须同功能授权方案/测试完成后解锁。A侧物理表名与写协议尚未设计的部分不能凭字段草案编码。

执行D采用r2，在执行区记录阶段、共享文件/关联范围、实际结果与偏差，证据仍写同一D-M03-01验证记录。与B/C通过仓库路径和真实OpenAPI交接，无跨会话通话前置。阶段I闭合不等于功能全部完成，剩余等待应写“方案D补阶段II详细设计/负责人确认具体决策”，不能再写“等A软件提供”。

下一步由方案D补本功能权威来源闭环设计及必要决策提案，执行D按已派阶段先行；阶段II/III验证后再设计同语义BitSet/缓存，不自动领取新编号或整个平台。无需总协调逐批审批。

### 修订影响

r2仅调整组织归属、公共文件操作和阶段安排；算法/预算/UNKNOWN/权限/真实测试断言均未降低。r1已开工者记录切换r2，只核对差额，不重做已有成果。当前方案D仍只写设计，不写业务、迁移、测试实现或生成物；本次无新增测试通过结论。

<a id="phase2"></a>
## 8. r3 阶段II｜多项预占如何改变检索结果（2026-12-14）

本节替代§7中阶段II尚未设计的部分。r2其余约束继续有效。[派发状态](../任务与需求/Agent-D任务清单.md)与[决策范围](../架构决策/决策002-预约提交协议.md#phase2)分别维护。代码基线见[阶段I记录](../验证记录/D-M03-01-权威检索快照与精确SQL基线.md)。本次设计无新增测试结论。

**业务终态**。患者甲整单两项需同一耗材共3份，第一项占设备E单元1，第二项有最小间隔。甲合法预占后，乙同一单元冲突，单元2时间仍空，但库存只有3份时乙也不能通过数量校验。甲本人换资源仍受患者时间阻塞。过期时钟已到但尚未回收仍占用。回收提交后，乙复读同时看到时间和数量恢复，甲重发旧操作不得复活。读侧先用显式合成输入证伪，写侧随后以真实事务重做这一整条链。

**依赖边界**。系统架构M1允许确定性候选fixture驱动交易测试。读侧可用测试参数关系，写侧只允许在隔离集成测试中注入可信整单候选、选择与尚无生产者的实际使用测试事实。真实身份、V38/39、锁、账、回执、事件、回收全部走实际Java与PG。缺实际使用、正式Plan生产者及授权选择链时不得注册生产写入口、定时扫描Bean、测试HTTP或开关绕过。不能用空集合替代未知。阶段I HTTP仍只输出原配置语义，下面的剩余域是内部计算，不改名覆盖configurationCandidates。执行D不等另一软件。

### 8.1 立即实施的读侧与基线修复

AvailabilityController.unavailable已有空体503，现有注解仅描述数据库/快照失败。同步补充无法在预算内形成最小合法响应的503语义，核对独立定制器、文档测试与真实导出。不得扩大公共安全配置。

1. 先复现 ResourceSearchService.enforceResponseBudget 的边界。SearchBudgets接受正整数，候选及三类版本详情均删尽仍可超过上限。保留二分前缀、必填引用和明确INCOMPLETE；最终再测实际UTF-8序列化长度。最小合法主体仍超限就走现有503无业务体路径，不能输出超限200或截断JSON。短路计数字节流允许到上限+1即停，若仅知下界须明确；保留已有精确observed断言。小上限、恰好、少一字节、极多limitation都测。计算末次展开/排序/序列化也检查单调时钟，超时丢弃未验证结果，能返回受限主体则UNKNOWN，否则503。时间预算为协作式，记录最大超时偏差，不能声称抢占中断。
2. 独立内部输入为不可变快照，含原r2冻结条目/配置、患者、请求窗口以及下列带租户和覆盖范围的事实。每组有来源状态、作用域、版本。测试显式给出来源，禁止Controller传入。事实不全返回UNKNOWN和缺项，完整的空关系只对已证明覆盖的范围有效。跨租户、反向区间、负余额、重复键冲突视为数据错误，不能静默忽略。一个unit只属于一个父资源。
   - unitBusy(unitId, allocationId, start, end, active)，patientBusy(patientId, itemId, start, end, active)。按active扣减，不能按expiresAt过滤。usage(unitId, actualStart, actualEnd?)独立，未结束扣至readEnd，跨窗口早已开始也读入。若有患者实际阻塞，纳入patientBusy，不能猜测结束。业务时间保持微秒、[)。
   - stock(consumableId, quantityUnit, total, reserved, consumed, version)，quota(bucketId, kind, parentId, day, zone, generalCapacity, generalHeld, generalUsed, reservedCapacity, definitionVersion, usageVersion)。所有数量按long精确加减，溢出拒绝。普通通道余量分别为total−reserved−consumed、generalCapacity−generalHeld−generalUsed；无授权不得借保留池。读侧以显式需求向量计算，写侧换算规则见已采纳的限定决策。
3. SQL基线复用ConfigurationIntervalBaseline，另给按unit分组的差集，切勿把不同unit的阻塞合并到父资源。固定批次数组或测试CTE参数关系，组合外完成，禁止拼接值。读取halo按r2并在聚合前过滤tenant、unit及交叠。输入覆盖校验成功后才允许coalesce空阻塞集。

    busy[u] = range_agg([s,e)) over (active allocation UNION ALL clipped usage) group by unit
    free[u] = intersect(parentOpenMinusBreakMaintenance, readSpan) - busy[u]
    patientFree = window - range_agg(active patient blocks intersect window)
    for each legal combination and unit mapping:
        D = intersection over patient and units of union([l+before,r-duration-after] for [l,r) in free if lower<=upper)
        D = D intersect serviceWindow intersect leadBounds intersect each local day slice
        keep each slice only if all its exact bucket keys and stock cover this item's demand

   SQL用tstzmultirange差集及unnest，Java独立用排序、区间归并、双指针差集，复用ExactAvailability/OffsetAvailability。允许复用上游组合枚举，必须在emitCandidate取得具体unit后用其剩余域。不能先在父级求空闲再复制给所有单元。缺定义/余额/时区不一致记缺口，已知余额为0才是确定排除。单项可行不推出整单可行。占用[09:30,09:45)，服务20分钟、前5后5、OPEN 09:00～10:30，合法闭起点为[09:05,09:05]与[09:50,10:05]。若实际使用09:20开始未结束，两个区间都消失。
4. 性能边界继承r2并合并计数。原始与展开区间（含按unit复制）累计20万，先limit+1探测，避免先物化无界笛卡尔积。相同父域未阻塞时可共享不可变列表。映射2000、累计unit选择2万、输出5万、20项/168h、读5秒/单SQL3秒/计算5秒。超限INCOMPLETE/UNKNOWN，固定整单复核不能使用截断部分。n条区间排序O(n log n)，归并线性，每映射按所涉区间总长扫描；按unit/患者预计算，不重复查库。

### 8.2 立即实施的整单固定安排复核

输入一个确定安排，含orderId/revision、完整item→ruleRef/digest、每项唯一的combinationId/定向替代/父资源→unit/服务开始、受信窗口与授权替代集合、预期配置及事实版本。只做验证，不做搜索。来源不齐UNKNOWN，版本过时STALE，已知违反返回REJECTED及item/类别，不泄露冲突患者，完全通过仅表示此输入下VALID。测试输入不可提升成生产Plan。

- 从冻结条目重建时长、各偏移、耗材需求、具体DAG，重新按当前能力、资质、安全和定向授权验证，复用CombinationLegality和SingleExamTimeVerifier，不能只测试开始是否落入生成器输出。确切条目集相等，无重复、删项或同父多单元冒充多设备。每项以服务开始所在政策时区日期选桶；服务及患者全程在窗口内，资源可伸出窗口。资源占用按各自偏移，患者另算。直接逐对检验外部事实及同单冲突，触边合法。
- 对每条V38边 p→i 校验 start_i ≥ serviceEnd_p + min_gap_seconds，独立检查患者准备清理不重叠。按unit和患者分组排序，相邻前end>后start即拒绝。按耗材、桶分别聚合整单需求后判余额。例：两项各需2及1，余2，逐项均可但整单必须拒绝。固定安排核验复杂度O(k log k + 边数 + 所查事实量)，k为展开占用数，复用r2规模上限。
- 参考测试安排：同日09:00～09:20与09:30～09:50、gap=600秒，无偏移且相同设备先后使用，设备普通额度2。第二项提前1微秒失败；第一项患者清理11分钟也失败。缺一组来源不能判VALID。测试合成事实放在test源集，生产模块不得出现默认全空供应器。

### 8.3 写侧数据设计（ADR002限定范围已确认）

2026-12-14负责人已批准r3限定提案。开工先查所有Flyway目录及A/D预留，在执行区登记下一可用号。已见V1 btree_gist、V38、V39，禁止改历史脚本。用正式可演进表结构，无第二套演示账本。迁移在隔离库验证，不部署线上。表名可等价调整。下述T=tenant_id uuid，ID为uuid，时刻timestamptz微秒有限，版本bigint正数，数量bigint非负，摘要小写SHA256 hex，字段默认NOT NULL。租户复合主外键，历史不级联删除。

| 关系 | 键、约束和用途 |
|---|---|
| booking_hold | PK(T,id)，principal_id、patient_id、order_id/revision引用同租户身份、患者和exam_order_revision，plan_id、plan_digest、不可变规范化安排jsonb、created_at < expires_at、state HELD/EXPIRED、version、released_at仅过期非空。部分唯一(T,order_id) WHERE HELD，唯一(T,plan_id)防旧方案复活，按(T,patient_id)查HELD数，部分索引(expires_at,T,id)扫到期 |
| hold_item | PK(T,hold_id,item_id)，绑定一致order_id/revision与V38具体binding复合FK，service_start/end、patient_span、patient_id、active。父Hold补对应复合唯一约束防错绑患者/修订。即患者阻塞，无重复患者占用表 |
| resource_allocation | PK(T,hold_id,item_id,unit_id)，引用hold_item及V39对应(kind,parent_id,unit_id)复合键，span、active。约束同一item内同父不可重复 |
| stock_balance / quota_balance | 分别PK(T,consumable_id)/(T,bucket_id)，FK V39，reserved/consumed或general_held/general_used、独立version。总数取锁定V39定义，不复制容量；余额版本和定义版本分开 |
| stock_reservation / quota_reservation | 分别PK(T,hold_id,item_id,consumable_id或bucket_id)，FK条目与余额，quantity>0，released_at可空。不可重算旧需求，保留释放明细，按余额键索引活跃行供对账 |
| operation_receipt | PK(T,principal_id,operation_type,idempotency_key)，key取UUID；request_digest、hold_id、created_at、创建结果jsonb。无密钥，无会话哈希。保留成功回执，不设自动清理 |
| occupancy_day_version | PK(T,subject_kind,subject_id,utc_day date)，kind=UNIT/PATIENT，version；用UTC日作内部冲突分区，非机构配额业务日。键由实际占用推导，禁止客户端传入 |

两种span为tstzrange，CHECK非空、左闭右开、两端非无界且isfinite(lower/upper)，分别EXCLUDE USING gist (tenant_id WITH =, unit_id WITH =, span WITH &&) WHERE (active)及患者同构约束。计划和现场事实未来分表。当前没有真实usage写入，绝不创建空usage表冒充READY。

余额只在核实V39至本次升级不存在其他库存/配额写方及历史扣减时，迁移回填每个定义的0预留/0已用、version=1。新建定义同事务创建余额（覆盖全部写路径，若用触发器复用V39的TG_TABLE_SCHEMA安全模式）。定义扩容只变定义版本，保留用量。缺行拒绝，禁止读时按初始量补零。跨表总量用条件更新和受保护写路径，不能用普通CHECK虚称跨表保证。若发现既有余额/未迁历史则停迁移并报告。升级与空库分别验证；失败回滚整次迁移，已发布仅前向修复。

### 8.4 内部预占协议（已确认，仅隔离基线）

- 测试驱动通过真实会话取得PATIENT本人，禁止以ADMIN代患者确认。候选在事务外由测试可信提供方建立，绑定T、本人principal与patient、order/revision、planId、有效截止、全安排及§8.2版本向量、窗口和显式替代同意。选择命令只给planId、digest、operationKey；重新取得可信内容并复算，不接受传入患者、用量或授权布尔值。确定性编码v1，固定字段顺序、UTF8、UUID小写、UTC整数微秒、整数数量、集合按规范化键排序、拒重复，SHA256。内部请求摘要覆盖v1/T/principal/HOLD/planId/digest。测试TTL=120秒、每患者最多2个活动Hold，仅隔离参数，无生产默认值。缺配置拒绝。
- 单次根事务READ COMMITTED，同一DataSource，所有回调REQUIRED，不嵌套独立提交。沿IdentityService.lockSessionIdentity的tenant FOR UPDATE→principal→auth_session→当前本人权限→患者及订单归属→回执。旧回执核验当前本人权限，异摘要IDEMPOTENCY_KEY_REUSED，同摘要返回原holdId、原到期与另读的当前状态，即使方案失效也不重新扣量。独立查回执同授权，未找到仅表示未见已提交结果。无回执才继续重验最新修订、发布及选择。租户锁保证同租户各合规写串行，必须检查停机/撤权/配置/发布及回收是否同序，未覆盖路径不能凭锁名推断安全。
- 复用withExamOrderRules、ExamOrderSupport.resolve、withCheckedResources与BookingResourceSupport.checkUnits/checkQuotas/validateAction。在identity内抽最小整单回调同时给出ResolvedResourceSelection与BookingConfiguration。现有withOrderBookingConfiguration仅返回后者，不能用它逐项独立提交或从请求伪造患者区间。按item UUID文本序处理，沿现有单项锁序，同租户先锁tenant；完整收集后按库存ID、桶ID、日期键稳定排序锁余额及版本。无版本行的占用日期仅在新协议完整覆盖且无历史时逻辑0，写时upsert。锁后再取clock_timestamp()重核会话、Plan有效期、每项BOOK政策和当前安全、冻结绑定、授权、人数上限、全部预期版本及§8.2。任何锁等待跨界按新时钟判定。实际占用测试事实只在隔离用例中显式供给；无该事实禁止通过。不得从只读RR中嵌套本写事务。
- expires=min(now+TTL,plan截止,最早患者或资源占用开始)，须严格大于now。按每项每父资源1份、耗材按冻结数量占普通桶和库存，聚合后各键只改一次。库存示意 UPDATE stock_balance SET reserved=reserved+:n,version=version+1 WHERE tenant_id=:t AND consumable_id=:id AND version=:v AND :n>0 AND :n<=:lockedTotal-consumed-reserved RETURNING version；桶同理。每键恰一行才继续。写Hold、条目、分配、余额、预留明细、按实际[lo,hi)从UTC日lo至hi−1µs对每个不同日期键加一、回执、事件和定时器，全部同事务。内部版本只覆盖此协议，不能删除r2全局VERSION_GAP。提交后才返回。
- 23P01及已知业务唯一冲突回滚并分类冲突，陈旧版本STALE，余额不足INSUFFICIENT，其他约束/SQL异常不吞。仅40P01/40001确定回滚允许同键整事务再试一次，锁超时返回可重试失败。连接丢失提交结果不明先查回执，禁止换键盲重试。失败不落成功回执；相同候选重试保持同键，换方案必须新键。事务内禁求解、网络发消息和长时间等待。

### 8.5 过期和检索复读（已确认，仅隔离基线）

复用TransactionalOutbox.append、DurableTimer.create，按K4现有校验生成v1信封，aggregate为Hold/id，创建版本1 HoldCreated，timerKey=hold-expire:<holdId>，独立事件HoldExpiryDue带预期版本1，到期释放版本2 HoldExpired。每类独立稳定eventId，payload仅holdId、版本、到期时刻，禁止患者资料。若现有契约限制事件名先做兼容核对。Timer.scan在事务外独立调用，仅将WAITING转FIRED并投递到Outbox，不代表已回收。不增MQ路由。测试取真实到期信封驱动同一内部处理函数，不能据此声称RabbitMQ消费已验。

兜底按到期索引有序无锁取最多100个键，每个独立短事务。系统回收只按可信持久键，先锁tenant（停用仍应清理，无用户读权限），再Hold，核对版本与状态，锁对应余额及日期键，再查数据库时钟。未到期保持原状；已EXPIRED或旧代次无副作用。HELD且now≥expires时以预留明细汇总，条件扣回reserved/held，检查非负与影响行数，标记全部条目/分配失活、明细释放、Hold转EXPIRED、相应版本各推进一次、追加HoldExpired。任何一步异常全回滚。迟到提醒无操作，不要求删除已触发timer。扫描与提醒可重复。扫描不持timer锁进入业务事务。尚无Confirm、实际消耗、取消或改约分支。

同一withReadOnlySnapshot连接内按键批读活动占用、患者、余额与版本，先读绑定后读事实，禁止二次开连接。读写测试用内部结果核对§8.1，真实使用仍MISSING，独立标记已知冲突与余额，禁止将整条结果升级为可预约。公共接口保留配置语义，生产来源未启用仍MISSING。

### 8.6 验收矩阵和证据

| 范围 | 触发与必须观察的终态 |
|---|---|
| 立即 | §8.1字节反例先红后绿，真实HTTP 200尺寸/503、权限、UNKNOWN不回退。seed=20261214至少1000小例，真实PG参数关系差集与独立Java逐微秒小域/端点±1µs对照，比较完整区间与单点。覆盖两unit、患者偏移、同单DAG、开放usage早于窗口、跨UTC日/本地DST、零余额与未知、预算截断。记录参数关系非生产数据；EXPLAIN ANALYZE BUFFERS与1/2000映射查询次数，无性能收益预设 |
| 迁移与竞争 | 空库和V39升级、新定义/扩容、错误租户FK、无穷区间和相邻边界。两真实连接屏障置于获取租户锁之前，不在锁内互等。两患者不同订单争同unit、同患者不同订单争同时间、不同unit争最后库存或普通额度分别恰一整单成功，失败方无部分事实。另绕过应用锁用隔离SQL竞争验证GiST和条件更新本身。无共同冲突且独立版本时两者可成 |
| 回滚与重放 | 最后一项冲突、最后余额不足、写回执/Outbox/Timer后抛异常，比较事务前后所有表及版本完全一致。提交后丢响应再查再发，仅一份扣量；异摘要、换人、跨租户、注销、停机、发布新规则、TTL越界和超上限拒绝。过期后同键只取旧结果 |
| 恢复与快照 | 实际时钟配短TTL，设屏障让等待跨界；计时器已FIRED但未处理仍占用。提醒重复、扫描并发、无消息兜底、释放中途失败重试，最终只释放一次。每键余额等于未释放明细和，未动保留池；无双活重叠。T1建立RR→T2预占提交→T1全旧→T3全新，释放重复该过程，不能同一快照读到半套事实；覆盖午夜结束不多加日版本 |

### 8.7 执行顺序与交接

**整批联合验收，读写之间无需再次请示。** 在同一隔离库贯穿§8.2双项算例，使用同一设备的unit1、普通额度2、另设保留额度1、耗材初始3且普通耗材额度3，其他必要资源及额度充足。两项分别耗2、1。每次另起RR快照读同一检索范围，断言如下。下面的数值是预期值，不是已测结果。

| 观察点 | 甲活动患者区间 / 设备unit1活动区间数 | 库存可用 / 设备普通余量 / 耗材普通余量 | 设备unit1同一UTC日占用版本相对起点 |
|---|---|---|---|
| 预占前 | 0 / 0 | 3 / 2 / 3 | 0 |
| 整单提交后 | 2 / 2 | 0 / 0 / 0 | +1 |
| 到期且Timer已触发，回收尚未提交 | 2 / 2 | 0 / 0 / 0 | +1 |
| 回收提交并重复处理后 | 0 / 0 | 3 / 2 / 3 | +2 |

全程unit2没有新增时间阻塞，保留额度未动。分别观察时间域和数量过滤，避免余额不足掩盖区间扣除错误。回收后用原键回放仍指向原EXPIRED记录，再由乙以新版本和独立合法方案、独立键竞争同一未来时段，应能成功预占。确保测试TTL及未来时间满足BOOK窗口。保存四次读结果、乙的结果、余额对账、明细和事件计数。相同参数调用两次回收还须证明版本不会加第三次。公共HTTP始终保持CONFIGURATION_ONLY/UNKNOWN。

先跑新增定向红测，按上表读侧→同批内部写侧→相关批末回归。复用[阶段I记录](../验证记录/D-M03-01-权威检索快照与精确SQL基线.md)的隔离副本、环境和Maven命令，纳入新增测试，写侧另跑DatabaseMigrationIT、TransactionalOutboxIT、DurableTimerIT及相关身份/订单/安全回归。测试时间按数据库时钟相对生成并满足合法政策，固定DST例注明适用时钟；不要平移生产时间。公开契约不变则验证生成文档差异，变化才更新真实导出。追加原记录及执行区，分记红测、定向、回归、导出实际时间/退出码、终态SQL、未测项、交B路径及偏差。不能把历次通过数累加。

本批完成读写联合验收后止于内部预占与过期复读。确认转预约、履约开始结束和真实消耗、实际usage安全写、生产Plan授权与全来源接通仍待后续修订，不能提前接入。ADR003/005、BitSet/Redis、CP-SAT、改约、MQ消费和前端均不在本批。无跨会话等待。

<a id="phase3"></a>
## 9. r4 阶段III｜从预占确认到实际履约，再由检索证明结果（2026-12-14）

当前以[D清单](../任务与需求/Agent-D任务清单.md)为准。M2-T01衔接M1交易与M3-T01最小履约依赖，F04-06～12、F06-04/05/11/12、F08-01～08/12相关子集。只验证内部Java用例。r3仍是隔离基线。2026-12-14负责人已采纳[ADR002 r4限定决策](../架构决策/决策002-预约提交协议.md#phase3)。执行D按§9.1～9.7一次完成修复、迁移、内部交易、真实履约数据读写与联合验收。方案未运行测试。

### 9.1 立即实施的前置修复与读侧契约

核对[原始记录§8](../验证记录/D-M03-01-权威检索快照与精确SQL基线.md)。BookingHoldAndExpiryIT四项及UnitAvailabilityAndVerifierIT三项专项有成功日志。三轮final-regression均BUILD FAILURE，依次为ExamOrderIT:186、AvailabilitySnapshotRuntimeIT:135、BookingResourceIT:99。第一、三轮见ExamOrderSupport.latest:23，第二轮见AvailabilitySnapshotReader.read:94。分次覆盖可保留，完整回归门禁仍开。未见同时记录数据库两时刻及版本的直接证据，WSL2回跳为待证假设。执行D在原报告追加勘误，保留原日志。

1. **规则选择**。两处现有SQL先过滤effective_at再倒排，可能漏掉刚发布的新版甚至退回旧版。ADR014只允许立即发布。用合成PG夹具分别造无发布、最新发布时间略晚于采样点且有旧版、同刻发布、正常前后两版及并发发布。先取同快照可见的最高source_version，再用同语句一次物化的clock_timestamp()核对生效时间；最新时间异常时不得接受较旧引用。写侧按原锁序锁内取样，RR批量查询统一取样。对暂时未来的最新行仅允许原事务内再采样一次，不sleep、不换快照，仍异常返回明确时间不可判定（内部可重试、HTTP 503），普通无发布/旧引用仍409。记录脱敏source_version、effective_at、数据库采样点、差值、隔离级别及事务阶段。禁止时间容差、将到期判定改成事务起点或用重跑冲绿。若失败非此原因，保留反例继续定位。同步503注解和实际导出。
2. **完整版本**。CanonicalHoldPlan.canonicalJson目前写完units即结束item，未把resourceVersions、quotaExpectations与expectedFactVersions纳入摘要。InternalBookingHoldService允许空向量，expVer非空才比较。新建采用显式v2，保留v1回执读取及原到期路径。沿r3规范加入每项资源(kind,id,v)、桶(id,definitionV)，及全单stock、quotaUsage、(subjectKind,id,utcDay,v)排序数组；同一字段只接受精确微秒，拒绝更细输入。由服务端从冻结安排、实际单位选择和完整患者/资源占用重算所需键，键集必须完全相等；新日期显式0，其余正数，缺失、重复、额外、非整单覆盖均拒绝。列表顺序变化摘要不变，任一版本改变摘要必变。更新旧成功夹具从真实快照构造完整值，保留empty作为拒绝用例。v1不原地补签、不允许确认，过期后重新选v2。
3. **回执优先**。createHold现先planProvider.find再进交易，成功后移除候选会导致重放失败。对合法命令用已认证本人短事务先查(T,principal,operation,key)，查有结果按持久化版本重算请求摘要、复核当前对象授权，同载荷回原结果和当前状态，异载荷拒绝。未命中再事务外取方案，锁内二查后方可执行。候选消失或摘要不符时也要二查处理并发成功。响应丢失、候选删除、改密/撤权、换人、并发同键和异载荷均要验。不能拿回执恢复过期Hold。
4. **检索完整性**。AuthorityFactsReader当前直接构造READY，实际用量可从optionalTestUsage注入。先用测试参数关系验证缺余额行、漏桶、缺患者、错tenant、无单位版本、窗口未覆盖、超预算和完全空闲的区别。把纯计算输入与真实读入口分开，实际接入前仍MISSING。预期键从冻结需求与候选推导，不从成功JOIN反推。可立即做差分、缺失断言及查询计数，不得用空表冒充真实生产者。

### 9.2 统一数据结构与约束（隔离实施已批准）

核对V40及所有迁移目录与两线预留，再在执行区登记新号。仅前向变更。T、时间、数量及复合FK继承§8.3；ID为uuid，版本正bigint，时间有限timestamptz，默认NOT NULL，?表示可空。沿用booking、availability、identity，禁止另一套余额、患者计划、回执或事件平台。

| 对象 | 增量及数据库防线 |
|---|---|
| booking_hold | V40只接受HELD/EXPIRED。扩展CONFIRMED，confirmed_at?仅确认非空且created_at≤confirmed_at<expires_at，released_at仍仅过期。把booking_hold_active_order改成(T,order_id)在HELD/CONFIRMED唯一，防同单重复承诺；持有上限/扫描索引仍仅HELD。历史摘要版本由canonical_plan区分，缺版本按旧格式处理 |
| appointment | PK(T,id)，唯一(T,hold_id)和(T,order_id)，复合FK到V40 Hold的本人/订单/修订，status、version、confirmed_at、completed_at?，按(T,patient_id,id)授权查询。确认后规则和计划仍从冻结绑定读取 |
| exam_task | PK(T,id)，唯一(T,hold_id,item_id)，复合FK到appointment及hold_item，确保同一hold。status、version、执行科室、checked_in_at?/started_at?/ended_at?、执行与结束主体?、recovery_status和reason?独立。CHECK时间有序、状态与时间相符。按预约取全部，索引未完成任务及计划结束关联查询 |
| hold_item / resource_allocation | active仍驱动原GiST。状态由Hold与task联合派生HELD/CONFIRMED/IN_SERVICE/RELEASED，过期及完成失活，原span不可删除。完成事务统一转换保护段，见§9.5 |
| actual_usage | 一任务每unit一行，PK(T,task_id,unit_id)，带hold_id/item_id，经复合FK精确关联task及V40分配。started_at、ended_at?、protected_until?，开放时后二者空，结束时start<end≤protected_until。按(T,unit_id)开放部分唯一，GiST排斥同主体[t0,protected_until)，开放上界无界，已关闭不可改写 |
| 患者实际占用 | 在exam_task持有patient_id并复合FK校验与appointment一致。started_at非空时使用同构患者GiST及开放唯一，patient_protected_until?同上。实际患者与设备独立，不能用设备记录推断患者 |
| 两类reservation | 加consumed_at?，与released_at互斥。两者均空为预留。活跃索引、到期汇总、对账全部改双空条件。余额沿用V40。由task和明细可追溯消耗 |
| operation_receipt | 扩V40仅CREATE_HOLD的CHECK以支持CONFIRM/CHECK_IN/START/COMPLETE。沿用hold_id，result_payload存实体ID、版本、时间与结果，任务操作摘要必须含taskId。当前状态另查。独立日志不存令牌 |
| usage_subject_version | PK(T,kind UNIT或PATIENT,id)，version。主体第一次真实使用前逻辑0，每次开始/完成各+1，覆盖未结束跨任意未来日的失效。只用于本事务事实，不能声称全局缓存已就绪 |

升级验收含现有HELD/EXPIRED、回执、Timer、余额，旧记录字节和业务含义不变。冲突数据阻断迁移，不删重，不DROP旧历史。V40区间约束要求有限，实际开放区间在独立表/表达式中表示，不放宽计划约束。V40原唯一键不足以建复合FK时增对应唯一键。实际事实写一次、仅允许空结束→有结束，禁止重复关闭、篡改与删除；Java条件更新与数据库约束/必要触发器联合守护。

### 9.3 共用命令与事务

- Java内部confirm(holdId, expectedHoldVersion, planDigest, operationKey)，checkIn/start/complete(taskId, expectedTaskVersion, operationKey)，查询本人预约进度或本人被派任务。Actor、T来自服务端，时间、数量、本人及资源均不可参数伪造。摘要含版本、T、principal、操作、对象、预期版本及适用digest。成功同事务回执、Outbox，重放先授权后比摘要，原成功和现状分列。重复换键按状态/版本拒绝。失败不留成功回执。r3确定回滚重试上限沿用。
- PATIENT仅本人确认与签到。执行者须EXAM_STAFF且staff_member有效、当前科室与冻结任务执行科室一致、staff_resource经本项STAFF分配指向本人。执行科室由冻结选择的检查室所属科室（V8 exam_room.department_id）推导，按V16 staff_resource.staff_id关联身份，缺少、多个不同科室或无符合条件的分派者，当前内部用例拒绝承接，不能猜默认管理者；如实际表不具备科室来源先报告。ADMIN不自动获得履约权限。完成时仍验当前操作者授权，设备停用不能抹去或阻止有权人员记录真实结束。原人失权时由另一满足同样分派条件者完成，否则保留开放并报人工接管，不伪造结束。
- 保留READ COMMITTED根事务及tenant行锁，依次tenant→principal/session→本人或员工/对象授权→回执→订单→Hold→预约及任务按ID→现有资源/单位及定义→余额/预留→版本。非锁定预读取仅用于发现ID，锁内重验。核对系统到期、停机、发布、改资质路径仍先tenant。独立短事务，无外部调用/求解/主动等待。最后核对会话和状态；设置局部锁等待及事务预算，沿r3区分确定回滚与未知结果。测试屏障在事务外协调，禁止让同一tenant锁双方互等。
- 状态冲突STALE/INVALID_STATE，越权DENIED，硬冲突RESOURCE_CONFLICT、实际占用USAGE_BUSY、未完成前驱DEPENDENCY_NOT_READY、时钟违反顺序CLOCK_UNCERTAIN、缺数据SOURCE_NOT_READY。内部结果不得透露他人预约。新Outbox事件按现有K4校验，AppointmentConfirmed及AppointmentCompleted以预约ID/新版本，TaskCheckedIn、TaskStarted、TaskCompleted以任务ID/新版本，事件ID按T/聚合/版本/类型稳定唯一，payload限关联ID及必要时刻。Timer提醒不是成功事件。

### 9.4 确认与到期的单一裁决点

1. 本人锁内读取v2规范安排，按v2字段顺序重新编码后比digest（不能直接hash jsonb::text），核验Hold、选择者、当前订单全量绑定、发布和服务窗口。ADR014确认前新发布拒绝，草稿不替代发布；确认后以历史修订为准。检查每一项、患者区间、分配精确集合、数量、定义与实际行一一对应。V40 Hold活跃期间禁止再用同单新键规避；成功确认后同样禁止。
2. 复用identity校验、Frozen规则、当前资源/成员/资质/日历维护、有效BOOK和FixedScheduleVerifier。现有ADMIN只读入口不得嵌入写事务，提取以已授权JdbcTemplate及同一连接读取有界固定键的加载逻辑；写侧不得调用全窗口组合搜索。两次检查用途分开：服务重算当前合法性，Verifier按冻结选择独立推导占用、DAG和需求，不能只检查返回码或调用原搜索器。未能完整验证拒绝。
3. 自占校验视图必须由服务器根据锁定Hold构造。仅排除核对一致的本Hold计划分配和患者段，不排除实际使用或同患者其他预约。数量按键令 own=本单未释放未消耗明细和，held=全体活动预留和，要求own=冻结需求、held=余额预留且0≤own≤held，consumed+held≤total。Verifier使用可用量total−consumed−held+own，仅用于复核，不回写。资源、成员、定义、配置版本按选定内容严格核对；占用日、usage和余额版本是动态冲突信号，不能拿预占前版本要求恒等。锁内重载并逐项重验全部事实，写入确认时观测版本留证。测试自身+1、无关资源变化、同桶其他合法预留与真实冲突。
4. 所有可能等待的业务锁取得后，最终用单条条件更新采样一次，伪SQL如下。以同一个t复核会话、BOOK提前量、计划截止和授权。若需Java复核则用RETURNING t在同事务完成，失败整笔回滚；不得 pre-check 后不再核时。

    WITH tick AS MATERIALIZED (SELECT clock_timestamp() AS t)
    UPDATE booking_hold h SET state='CONFIRMED', confirmed_at=t, version=h.version+1
    FROM tick WHERE h.tenant_id=:T AND h.id=:id AND h.state='HELD'
      AND h.version=:expected AND h.created_at<=t AND t<h.expires_at
    RETURNING h.id,h.version,t

   零行按已锁状态诊断，恰到期拒绝；过期事务同锁、仅HELD且t≥expires_at可释放。确认赢后插入唯一预约和全部SCHEDULED任务、成功回执及事件，无第二份占用/扣量，版本仅推进发生变化的聚合。原Timer可照常到达，HoldExpiryService终态NOOP；不在持timer锁时反向进入业务事务。到期赢后不得复活。结果按锁内判定点生效，即使提交返回晚于到期。确认失败不主动释放原有效预占。
5. v2新Hold接真实usage后，创建同样复查全部事实，不能继续传Optional.of(emptyList)。新增主体版本并入v2规范向量，按unit和患者精确键集。本批直接规划含主体版本的完整v2，先用纯编码测试验证，再由真实快照取值，不为无生产者伪造版本。若已落无主体版本的摘要，追加新格式号，不重解释旧摘要。

### 9.5 实际履约与不可逆事实

- checkIn逐任务SCHEDULED→WAITING，记录本人和数据库时刻。预约按聚合全量推导，全部完成为COMPLETED，否则有执行中或已完成为IN_PROGRESS，其次有签到为CHECKED_IN，否则CONFIRMED。返回已完成数/总数、当前与后续任务及恢复标志。禁止部分完成被覆盖。仅处理合成合法签到，不设迟到/未到场阈值。
- start仅WAITING，锁内取t，要求已签到且serviceStart≤t<serviceEnd。按V38具体边检查每个前驱已COMPLETED且t≥actualEnd前驱+gap，并检查患者清理。服务实际结束未知，不因计划结束自动关闭。按冻结时长/偏移基于t预测[t−before,t+d+after)，当前设备/房间/人员可用、人员在岗、资质兼容及整个预计区间有排班无维护。独立查所有其他计划和实际患者/unit段，准备段也不可撞，任何已知冲突拒绝。若超出授权计划范围且机构未定义处理方式，标记需协调，不擅自移动其他任务。合成流程允许同日计划内稍晚开始且预计尾段延伸仅在全部硬约束重验通过、未遇后约且不跨配额日时；不重写原计划。已确认后新发布不改变旧需求，仍逐项重验当前安全。
- 开始同事务插入所有实际unit开放记录、置患者实际开放，记录真实开始和操作者。对当前item每份未结明细做条件转换reserved−=q、consumed+=q，general_held−=q、general_used+=q，更新明细consumed_at及余额版本。每键影响行数必须匹配。服务已开始后不允许到期、取消或重试退回消耗。预留转实耗前后普通余量不变。版本、回执、事件同提交。
- complete仅IN_SERVICE。一次采样t>实际开始，结束所有该任务开放行并核对完整数量。分别令protected_until=max(对应计划结束,t+对应清理)，实际服务时长=t−实际开始，另存或从绑定读预计时长。保护段包含实际服务和尾段，展示实际服务只用started_at/ended_at。置计划active=false与实际尾段写入同事务，读者不能见释放空洞。未使用的准备段保留计划历史供审计。完成不再扣费、不因新发布/事后停机/后约冲突拒记结束。时钟逆序不捏造时间，保持开放并返回人工处理原因。关闭失败整笔回滚。完成后所有受影响计划日按§8 UTC键推进，实际主体版本分别每次变化加一。
- 预计结束已过且仍开放，或实际保护侵入后约时，按当前机构和unit/患者交叠定位受影响未开始任务。保留后约和原事实，标注AT_RISK及原因、事实引用和检测时刻。复用同一有界检测用例，在进度核查的显式内部检测命令、完成时和后项尝试开始时验证；读操作不写。每批按结束时刻和任务ID稳定分页≤100，返回续查键及未完成标志，重复标注不重复推进。拒绝开始的事务若回滚，由独立授权检测事务重读后标注，不能提交半套消耗。资格/时间冲突不得自动清除风险。提供授权检查人员按任务查看原因、保留人工接管待办；不宣称已实现事故审批、重排或完整F17。

### 9.6 由真实数据驱动内部检索

AuthorityFactsReader在r2同一RR连接按完整键组批读V40活跃行、余额、患者实际状态、actual_usage和主体版本。查询actualStart<readEnd AND (protectedUntil IS NULL OR protectedUntil>readStart)，未结束截至readEnd；不能仅取ended_at为空或只读窗口开始后的使用。tenant/患者/单位键绑定。患者实际段独立并入patientBusy，开放的同人换设备也阻塞。按服务起点业务日扣普通桶。每个来源标注范围、读取时刻、版本，漏余额/漏配置/漏覆盖显式UNKNOWN，数据库错拒绝，禁止catch成空。真实空使用集合只有生产者与读取范围均已验证才合法。移除主代码中optionalTestUsage和可注入空事实的写入口；合成安排仍只在test源集中构建。

- 合并配置、活动行及展开差集预算，LIMIT+1先探测，固定表组查询，不按候选访问DB。连接内只做有界批读/PG差集，事务外用InternalAvailabilityEvaluator和独立Java端点校验。比较同一快照、同一精度、同一截断范围。时间域先扣冲突再做数量过滤；每项候选、整单VALID、最终确认是不同结论。保留r2时间与规模上限；若无法判定，返回UNKNOWN和限制原因。
- 跨日失效算例：周一23:55开始且周二00:30仍未结束，查询只含周二；即使计划日无变更，主体版本变化必须使读者看到阻塞。关闭后直至清理尾端仍阻塞，恰好触边允许。无Redis或统一投影完成声明。集成验证走现有ADMIN受信快照入口的内部服务，非患者交易授权。公开resource-search维持配置语义，不能把内部测试数据对外发布。不新增业务HTTP，r4不会宣称生产可预约。

#### 9.6.1 方案D给出的计算方法与独立判据（r4 补充）

以下是§9.1～9.6的建议实现，供执行D直接采用。优先复用已有算法。排序、索引、分组与等价SQL可按实测调整，记录反例、改法及等价证据。已确认的边界、授权、事务、时钟、占用和消耗语义不能随算法替换改变。所有算例为合成测试预期。

**A. 从真实选择推导版本键。** 对任务i、主体x（患者或具体unit），用冻结规则得到计划占用 P(i,x)=[sᵢ−bᵢₓ,sᵢ+dᵢ+aᵢₓ)。按V39父资源键构造配置版本，按具体unit和患者构造动态键，两者不能互换。先校验每个条目内原始列表无重复，再对整单取并集，同资源跨项复用时预期版本必须一致。

    Kday = union {(kind,x,D) | D从UTC日(lower(P))至UTC日(upper(P)−1µs)}
    Kusage = distinct {(kind,x)}，即使当天没有实际行也必须有键
    Kstock = distinct 冻结耗材ID
    Kquota = distinct lookup(T,kind,parentId或耗材ID,政策时区内服务起始日)
    各向量先比键集，再逐键比值。桶定义版本与用量版本分开。

例如[23:55,次日00:00)仅一个日期键，延长1µs就有两个。主体版本仍只需一个。缺失键与显式0不同。按§9.2允许的逻辑0以真实协议覆盖为前提。规范化排序O(k log k)、空间O(k)，k为实际键数；按§8预算提前计数。建Hold比较预期向量，Confirm的动态量改按B重验，不能用预占前动态版本做全量相等判断。

**B. 自占与消耗守恒。** 每个库存或普通桶键k分别计算，禁止跨键相抵。Q为库存总数或普通容量，H为全体未结预留，C为已耗量，O为本Hold未结预留，N为从冻结条目重算的需求。精确匹配(hold,item,key,quantity)后才聚合。普通剩余 F=Q−H−C。确认要求0≤O≤H、O=N、F≥0且N≤F+O。给Verifier使用排除自身后的H−O，账表不做临时更新。患者与unit仅剔除匹配本Hold的计划行，实际行始终保留。

| 事务 | H变化 | C变化 | F变化 |
|---|---:|---:|---:|
| 预占n | +n | 0 | −n |
| 确认 | 0 | 0 | 0 |
| 过期释放未结n | −n | 0 | +n |
| 开始消耗本项n | −n | +n | 0 |
| 结束或幂等回放 | 0 | 0 | 0 |

例Q=10,H=8,C=1,O=N=3，外部只余1，本单可复核量4。首项消耗2后H=6,C=3,F仍为1。若两项预留被对调而总和相等，必须在聚合前拒绝。独立SQL分别按键汇总明细与余额再比较，不能把两类明细直接连表相乘。

**C. 时间、现场和后约风险。** 半开区间交叠当且仅当 max(l₁,l₂)<min(r₁,r₂)。对前驱集合Pred(i)，最早开始下界 L=max(计划服务开始,签到时刻,max(前驱实际结束+gap))，无前驱省略末项，任何前驱未完成直接拒绝。锁后t须满足L≤t<计划服务结束。另对各主体逐一检查[t−b,t+d+a)全段，不能用L代替准备和清理校验。服务完成于e，保护上界 hₓ=max(upper(P(i,x)),e+aᵢₓ)，实际阻塞为[实际开始,hₓ)，开放时查询截到readEnd。每个主体独立算hₓ。

例如甲设备计划占用至09:35，实际结束09:47，清理5分钟，则保护至09:52。乙设备准备3分钟，单就该设备而言，服务09:55可触边，09:54:59.999999冲突。甲若09:20提前结束，仍保护至09:35。若乙为同患者且前驱间隔10分钟，还须通过09:57下界及患者自身偏移。时间域复用§8.1差集与闭起点交集，独立Verifier逐段直接判交，不得用生成器输出自证。

**D. 有界影响定位。** 仅找直接相交的未开始任务。开放使用对检索阻塞至查询上界；风险检测按已发生侵入和预计结束超时分别记录，不把无限未来全部判为事故。

    取固定检测截止τ及源任务版本，读取受影响unit与患者
    开放且τ超过预计结束，记录源任务超时；已发生区间取[实际开始,τ)
    已关闭按各主体取[实际开始,hₓ)，保留清理保护
    批查同租户、同主体、非自身、仍待执行的相交计划
    按任务ID去重，稳定排序(计划结束,任务ID)，严格大于续查键，取101条
    最多处理100条，依次锁内复核；第101条只表示还有下一页
    若源已变化则重算；同一来源同一原因重复命中不重复产生副作用

续查绑定租户、源任务、源版本和τ，游标取最后检查的键。扫描期间新变化由下一轮重查，不能宣称跨事务全局快照。无交叠不得标记后约。不在检测中改约或释放。用EXPLAIN记录实际扫描行、去重成本及分页时间；LIMIT不能证明数据库只扫描100行。验证同任务命中患者和两个unit仍只记一次，同一结束时刻101个任务无漏页，重复检测版本不变。固定整单验证按主体排序O(n log n + E)，E为依赖边数，外部冲突检查另计实际命中行数；不做全租户任务两两比较。

### 9.7 证伪清单、预算与交接

先红测。§9.1立即执行三处失败反例、摘要与版本、候选失效回执、来源缺失及相关权限回归。其余已获批，由同一执行D连做，不在迁移/确认/履约之间等待。使用真实PG、V40升级和空库、现有身份和会话，冻结任务绑定，实际写路径禁止Mock。读侧持续保留seed=20261214的差分。测试时长使用合法的短时合成规则与数据库相对未来窗口，预先确认约束下限；不能改生产时钟。边界等号用确定性谓词测试配合真实PG等锁跨界，禁止靠毫秒sleep碰运气。屏障有超时和失败清理。

**贯穿算例**。同一检查室科室、有授权检查人员、两项共用设备unit1、gap>0、耗材分别2和1；库存总量3、设备普通额度2、耗材普通额度3，其他额度足够。第二项排在实际前驱结束+gap及清理以后。每步另开快照核对下表。数值均为预期，库存和额度栏记预留/已用。

| 状态 | 活动患者计划数 | unit1开放实际数 | 库存 | 设备普通额 | 耗材普通额 | 已完成 |
|---|---:|---:|---|---|---|---:|
| Hold→确认→签到 | 2 | 0 | 3/0 | 2/0 | 3/0 | 0 |
| 首项开始 | 2 | 1 | 1/2 | 1/1 | 1/2 | 0 |
| 首项完成 | 1 | 0 | 1/2 | 1/1 | 1/2 | 1 |
| 次项开始 | 1 | 1 | 0/3 | 0/2 | 0/3 | 1 |
| 全部完成且迟到提醒重放 | 0 | 0 | 0/3 | 0/2 | 0/3 | 2 |

终态独立SQL断言每键reserved/held等于双空明细和，consumed/used等于已耗明细和，二者和不超容量；保留池未动；同租户同unit和同患者实际段自连接重叠数0，完成任务开放数0，未完成任务不得伪造结束；按操作查回执、事件唯一、主体版本及原安排不变。余额为0时另用足量对照组验证时间确实恢复，避免数量过滤遮蔽区间错误。

| 场景 | 触发及断言 |
|---|---|
| 确认与回收 | T1持租户锁，T2到期前已发起确认，查pg_stat_activity/pg_locks证明等待，数据库时钟过期后放行，确认不能成功。反向在确认条件更新后、提交前暂停跨界，回收等待，确认提交后回收NOOP。再测确认回滚后回收赢、重复提醒、两个不同键同时确认、已确认同订单重Hold。仅一个终态，一份预约或一次释放 |
| 版本与权限 | 发布/停机/资格撤销/撤销会话分别抢先提交，旧确认拒绝；确认先赢后发布保留历史，停机后禁止开始。篡改digest、删一行预留、伪造单位、跨租户、同科未分派、跨科、本人以外签到、管理员代执行均拒绝。每种命令成功后删候选并丢响应重放，异载荷和撤权拒绝 |
| 现场安全 | 无签到、前驱未完、实际gap差1µs、患者换设备、超时侵入后约、清理尾段、跨日开放、重复开始、停机后有权完成。构造两个原计划相邻任务，首项延迟结束，后项不得创建实际行或消耗，原计划保存且风险可见。隔离直接SQL竞争单独验证unit及患者GiST，防租户锁掩盖约束 |
| 故障与快照 | 确认更新后/最后任务插入后、开始最后unit后/余额转换后、完成最后实际关闭后/聚合终态后及各回执Outbox后抛错。分别比对事务前后完整表、版本、事件。RR屏障覆盖确认、开始、完成，旧读全旧新读全新；额外检查连接身份、只读拒写及无N+1 |
| 回归证据 | 对照r3完整命令加入新增类，保留BookingHoldAndExpiryIT、UnitAvailabilityAndVerifierIT、三处失败类、迁移、身份权限、规则资源、Timer/Outbox、OpenAPI。记录PG版本、种子、EXPLAIN ANALYZE BUFFERS、行数、锁等待、命令和退出码。至少一次同一源码完整命令退出0方可称宽回归通过；失败保留，定向通过不顶替 |

在[原验证记录](../验证记录/D-M03-01-权威检索快照与精确SQL基线.md)追加r4及执行区，记录改动、耗时、日志、原始终态和NOT RUN。若入口描述变化则真实导出并比较59路径93操作基线，禁止注册内部写路由。保留旧B/C代码证据与OR-Tools未解决边界。r4验收后再由方案D设计D-M03-02同语义BitSet与精确回源对照；ADR003/005、正式计划授权、患者写接口、取消改约、MQ消费、自动事故恢复和整个模块交付均未在本批批准。
