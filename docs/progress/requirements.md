# MedSlot 逐项需求追踪

更新日期：2026-12-08。唯一业务基线为[原交付书](../MedSlot_项目研发交付书.md) F01–F22，共 267 个细项。规格迁移前使用真实旧路径，M0-T04 统一更新。

当前全部 NOT_STARTED：没有应用源码、测试或业务验证。任务和主责是开发计划，不表示 Agent 已领取或实现完成；风险 ID 见 [M0 审查](../M0_REVIEW.md)，M 任务定义见 [开发计划](../DEVELOPMENT_PLAN.md)，A/B/C 工作包和依赖见 [后端开发手册](../DEVELOPMENT_HANDBOOK.md)。每项只有一个主责，协作者提供依赖/复核；同一实现可覆盖多个 ID，但须分别指向适用断言。

状态仅允许 `NOT_STARTED / IN_PROGRESS / IMPLEMENTED / VERIFIED / BLOCKED / OUT`。实际通过相应验收才可 VERIFIED，教学缺失时交付门禁仍未关闭。实现/测试字段填写真实相对路径及符号，证据填实际命令与结果；不存在时使用“—”，不得填写猜测类名。OUT 只用于明确排除项，本表 MUST 细项不能自行置 OUT。

| ID | 需求基线描述 | CORE/定位 | 首次/完善任务（规划） | 状态 | 实现位置 | 测试位置 | 验收证据 | 风险 | 教学链接 | 主责 Agent | 协作 Agent | 手册工作包 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| F01-01 | 机构创建、编辑、启停；停用时禁止新的业务分配，既有记录保留，未结束任务进入明确处理流程。 | SUPPORT | M1-T01；M6-T01 | NOT_STARTED | — | — | NOT RUN | R16 | — | A | B/C | A1 |
| F01-02 | 科室管理与机构归属，不允许跨租户绑定。 | SUPPORT | M1-T01；M6-T01 | NOT_STARTED | — | — | NOT RUN | R16 | — | A | B/C | A1 |
| F01-03 | 患者基础信息及预约所需最小字段，不保存真实患者数据。 | SUPPORT | M1-T01；M6-T01 | NOT_STARTED | — | — | NOT RUN | R16 | — | A | B/C | A1 |
| F01-04 | 工作人员管理，区别于设备/人员资源的可调度能力。 | SUPPORT | M1-T01；M6-T01 | NOT_STARTED | — | — | NOT RUN | R16 | — | A | B/C | A1 |
| F01-05 | 角色分配与权限管理。 | SUPPORT | M1-T01；M6-T01 | NOT_STARTED | — | — | NOT RUN | R16 | — | A | B/C | A1 |
| F01-06 | 按机构、科室及业务对象限制访问。 | SUPPORT | M1-T01；M6-T01 | NOT_STARTED | — | — | NOT RUN | R16 | — | A | B/C | A1 |
| F01-07 | 登录、身份验证、会话管理及退出/失效。 | SUPPORT | M1-T01；M6-T01 | NOT_STARTED | — | — | NOT RUN | R16 | — | A | B/C | A1 |
| F02-01 | 设备类型、能力、所属科室管理。 | SUPPORT / C1 | M1-T01/T02/T04；M3-T01/T02 | NOT_STARTED | — | — | NOT RUN | R04/R07/R13/R17 | — | A | B/C | A1/A2/A4 |
| F02-02 | 可调度医生、技师及其服务资源身份管理。 | SUPPORT / C1 | M1-T01/T02/T04；M3-T01/T02 | NOT_STARTED | — | — | NOT RUN | R04/R07/R13/R17 | — | A | B/C | A1/A2/A4 |
| F02-03 | 人员资质管理，限制可执行检查与设备操作范围。 | SUPPORT / C1 | M1-T01/T02/T04；M3-T01/T02 | NOT_STARTED | — | — | NOT RUN | R04/R07/R13/R17 | — | A | B/C | A1/A2/A4 |
| F02-04 | 检查室管理，记录支持项目及设备兼容关系。 | SUPPORT / C1 | M1-T01/T02/T04；M3-T01/T02 | NOT_STARTED | — | — | NOT RUN | R04/R07/R13/R17 | — | A | B/C | A1/A2/A4 |
| F02-05 | 支持独占、固定容量及简化消耗型资源；患者自身是独占时间资源。 | SUPPORT / C1 | M1-T01/T02/T04；M3-T01/T02 | NOT_STARTED | — | — | NOT RUN | R04/R07/R13/R17 | — | A | B/C | A2 |
| F02-06 | 工作排班、休息、开放时间配置。 | SUPPORT / C1 | M1-T01/T02/T04；M3-T01/T02 | NOT_STARTED | — | — | NOT RUN | R04/R07/R13/R17 | — | A | B/C | A1/A2/A4 |
| F02-07 | 维护窗口配置；变更影响既有预约时进入事故流程。 | SUPPORT / C1 | M1-T01/T02/T04；M3-T01/T02 | NOT_STARTED | — | — | NOT RUN | R04/R07/R13/R17 | — | A | B/C | A1/A2/A4 |
| F02-08 | 正常、停机、维护、待恢复运营状态管理。 | SUPPORT / C1 | M1-T01/T02/T04；M3-T01/T02 | NOT_STARTED | — | — | NOT RUN | R04/R07/R13/R17 | — | A | B/C | A1/A2/A4 |
| F02-09 | 合法替代设备/人员配置，不能只按名称判断。 | SUPPORT / C1 | M1-T01/T02/T04；M3-T01/T02 | NOT_STARTED | — | — | NOT RUN | R04/R07/R13/R17 | — | A | B/C | A1/A2/A4 |
| F02-10 | 设备、人员、房间合法组合管理。 | SUPPORT / C1 | M1-T01/T02/T04；M3-T01/T02 | NOT_STARTED | — | — | NOT RUN | R04/R07/R13/R17 | — | A | B/C | A1/A2/A4 |
| F02-11 | 固定资源容量；可拆分为独立容量单元，不支持任意动态容量曲线。 | SUPPORT / C1 | M1-T01/T02/T04；M3-T01/T02 | NOT_STARTED | — | — | NOT RUN | R04/R07/R13/R17 | — | A | B/C | A2 |
| F02-12 | 每日服务配额、预留配额、释放和授权转换；权威事务内扣减。 | SUPPORT / C1 | M1-T01/T02/T04；M3-T01/T02 | NOT_STARTED | — | — | NOT RUN | R04/R07/R13/R17 | — | A | B/C | A2 |
| F02-13 | 查询预占、正式占用和现场实际使用状态。 | SUPPORT / C1 | M1-T01/T02/T04；M3-T01/T02 | NOT_STARTED | — | — | NOT RUN | R04/R07/R13/R17 | — | A | B/C | A2/A4 |
| F03-01 | 检查项目名称、类别、服务说明。 | SUPPORT / C3 前置 | M1-T01；M3-T01 | NOT_STARTED | — | — | NOT RUN | R02/R13 | — | A | B/C | A1 |
| F03-02 | 项目所需设备、人员、房间及资源数量。 | SUPPORT / C3 前置 | M1-T01；M3-T01 | NOT_STARTED | — | — | NOT RUN | R02/R13 | — | A | B/C | A1 |
| F03-03 | 预计服务时长配置。 | SUPPORT / C3 前置 | M1-T01；M3-T01 | NOT_STARTED | — | — | NOT RUN | R02/R13 | — | A | B/C | A1 |
| F03-04 | 准备和清理时间配置，明确占用哪些资源。 | SUPPORT / C3 前置 | M1-T01；M3-T01 | NOT_STARTED | — | — | NOT RUN | R02/R13 | — | A | B/C | A1 |
| F03-05 | 固定可配置缓冲（DEFAULT），吸收耗时波动。 | SUPPORT / C3 前置 | M1-T01；M3-T01 | NOT_STARTED | — | — | NOT RUN | R02/R13 | — | A | B/C | A1 |
| F03-06 | 检查任务依赖 DAG，禁止循环依赖。 | SUPPORT / C3 前置 | M1-T01；M3-T01 | NOT_STARTED | — | — | NOT RUN | R02/R13 | — | A | B/C | A1 |
| F03-07 | 检查间隔规则（机构审核配置，不做空间路径）。 | SUPPORT / C3 前置 | M1-T01；M3-T01 | NOT_STARTED | — | — | NOT RUN | R02/R13 | — | A | B/C | A1 |
| F03-08 | 开放预约日期、提前预约期限。 | SUPPORT / C3 前置 | M1-T01；M3-T01 | NOT_STARTED | — | — | NOT RUN | R02/R13 | — | A | B/C | A1 |
| F03-09 | 取消和改约允许条件。 | SUPPORT / C3 前置 | M1-T01；M3-T01 | NOT_STARTED | — | — | NOT RUN | R02/R13 | — | A | B/C | A1 |
| F03-10 | 候补资格、邀请期限、顺序规则。 | SUPPORT / C3 前置 | M1-T01；M3-T01 | NOT_STARTED | — | — | NOT RUN | R02/R13 | — | A | B/C | A1 |
| F03-11 | 规则版本、生效时间、修改记录；禁止 Agent 自行改变。 | SUPPORT / C3 前置 | M1-T01；M3-T01 | NOT_STARTED | — | — | NOT RUN | R02/R13 | — | A | B/C | A1 |
| F03-12 | 由授权人员录入或合成生成合法待检查任务单；患者和 Agent 不得开具检查。 | SUPPORT / C3 前置 | M1-T01；M3-T01 | NOT_STARTED | — | — | NOT RUN | R02/R13 | — | A | B/C | A1 |
| F04-01 | 查询可提供的检查项目。 | C2 | M2-T01/T03 | NOT_STARTED | — | — | NOT RUN | R02/R05/R08 | — | B | A/C | B1/B2 |
| F04-02 | 指定日期可用性查询。 | C2 | M2-T01/T03 | NOT_STARTED | — | — | NOT RUN | R02/R05/R08 | — | B | A/C | B1/B2 |
| F04-03 | 有界日期范围查询，防止无上限计算。 | C2 | M2-T01/T03 | NOT_STARTED | — | — | NOT RUN | R02/R05/R08 | — | B | A/C | B1/B2 |
| F04-04 | 指定设备可用时间查询。 | C2 | M2-T01/T03 | NOT_STARTED | — | — | NOT RUN | R02/R05/R08 | — | B | A/C | B1/B2 |
| F04-05 | 指定人员可用时间查询。 | C2 | M2-T01/T03 | NOT_STARTED | — | — | NOT RUN | R02/R05/R08 | — | B | A/C | B1/B2 |
| F04-06 | 设备、人员、房间、患者共同可用性计算。 | C2 | M2-T01/T03 | NOT_STARTED | — | — | NOT RUN | R02/R05/R08 | — | B | A/C | B1/B2 |
| F04-07 | 满足完整服务、准备与清理需求的连续区间检索。 | C2 | M2-T01/T03 | NOT_STARTED | — | — | NOT RUN | R02/R05/R08 | — | B | A/C | B1/B2 |
| F04-08 | 排除患者已有预约冲突。 | C2 | M2-T01/T03 | NOT_STARTED | — | — | NOT RUN | R02/R05/R08 | — | B | A/C | B1/B2 |
| F04-09 | 排除资质或能力不符的资源。 | C2 | M2-T01/T03 | NOT_STARTED | — | — | NOT RUN | R02/R05/R08 | — | B | A/C | B1/B2 |
| F04-10 | 返回满足兼容关系的资源组合，而非单纯时间交集。 | C2 | M2-T01/T03 | NOT_STARTED | — | — | NOT RUN | R02/R05/R08 | — | B | A/C | B1/B2 |
| F04-11 | 合法替代资源查询。 | C2 | M2-T01/T03 | NOT_STARTED | — | — | NOT RUN | R02/R05/R08 | — | B | A/C | B1/B2 |
| F04-12 | 缓存缺失、过期或候选不足时权威回查；不得把裁剪候选无解冒充全局无解。 | C2 | M2-T01/T03 | NOT_STARTED | — | — | NOT RUN | R02/R05/R08 | — | B | A/C | B1/B2 |
| F05-01 | 支持单项检查预约。 | C3 | M2-T02/T03 | NOT_STARTED | — | — | NOT RUN | R02/R08 | — | B | A/C | B3 |
| F05-02 | 支持多项检查作为一个组合计划求解。 | C3 | M2-T02/T03 | NOT_STARTED | — | — | NOT RUN | R02/R08 | — | B | A/C | B3 |
| F05-03 | 患者日期、时间窗口和最晚结束时间。 | C3 | M2-T02/T03 | NOT_STARTED | — | — | NOT RUN | R02/R08 | — | B | A/C | B3 |
| F05-04 | 指定人员/设备及合法替代资源偏好。 | C3 | M2-T02/T03 | NOT_STARTED | — | — | NOT RUN | R02/R08 | — | B | A/C | B3 |
| F05-05 | 管理不可违反的硬约束。 | C3 | M2-T02/T03 | NOT_STARTED | — | — | NOT RUN | R02/R08 | — | B | A/C | B3 |
| F05-06 | 管理可优化的软偏好。 | C3 | M2-T02/T03 | NOT_STARTED | — | — | NOT RUN | R02/R08 | — | B | A/C | B3 |
| F05-07 | 按前置依赖安排合法任务顺序。 | C3 | M2-T02/T03 | NOT_STARTED | — | — | NOT RUN | R02/R08 | — | B | A/C | B3 |
| F05-08 | 同日组合调度。 | C3 | M2-T02/T03 | NOT_STARTED | — | — | NOT RUN | R02/R08 | — | B | A/C | B3 |
| F05-09 | 在机构规则及用户条件允许时跨日期组合预约。 | C3 | M2-T02/T03 | NOT_STARTED | — | — | NOT RUN | R02/R08 | — | B | A/C | B3 |
| F05-10 | 优化检查间等待时间。 | C3 | M2-T02/T03 | NOT_STARTED | — | — | NOT RUN | R02/R08 | — | B | A/C | B3 |
| F05-11 | 生成有限数量的合法候选方案；无需通用 Pareto 优化。 | C3 | M2-T02/T03 | NOT_STARTED | — | — | NOT RUN | R02/R08 | — | B | A/C | B3 |
| F05-12 | 比较总跨度、等待、日期与偏好代价。 | C3 | M2-T02/T03 | NOT_STARTED | — | — | NOT RUN | R02/R08 | — | B | A/C | B3 |
| F05-13 | 独立验证全部业务约束。 | C3 | M2-T02/T03 | NOT_STARTED | — | — | NOT RUN | R02/R08 | — | B | A/C | B3 |
| F05-14 | 区分可行、已证无解、未知/超时、候选范围受限及失效。 | C3 | M2-T02/T03 | NOT_STARTED | — | — | NOT RUN | R02/R08 | — | B | A/C | B3 |
| F06-01 | 患者选择具体候选方案（Plan ID + digest）。 | C1 | M1-T02/T03/T04 | NOT_STARTED | — | — | NOT RUN | R03/R04/R05/R06/R17 | — | A | B/C | A2/A3 |
| F06-02 | 原子预占方案全部必要资源与配额。 | C1 | M1-T02/T03/T04 | NOT_STARTED | — | — | NOT RUN | R03/R04/R05/R06/R17 | — | A | B/C | A2/A3 |
| F06-03 | 临时预占具有服务端有效期和用户持有数量上限。 | C1 | M1-T02/T03/T04 | NOT_STARTED | — | — | NOT RUN | R03/R04/R05/R06/R17 | — | A | B/C | A2/A3 |
| F06-04 | 有效预占转换为正式预约，校验状态、时钟、版本及授权。 | C1 | M1-T02/T03/T04 | NOT_STARTED | — | — | NOT RUN | R03/R04/R05/R06/R17 | — | A | B/C | A2/A3 |
| F06-05 | 并发竞争时拒绝非法占用，允许有界替代或重试。 | C1 | M1-T02/T03/T04 | NOT_STARTED | — | — | NOT RUN | R03/R04/R05/R06/R17 | — | A | B/C | A2/A3 |
| F06-06 | 预占超时回收（持久化定时任务、扫描兜底及必要的惰性清理）。 | C1 | M1-T02/T03/T04 | NOT_STARTED | — | — | NOT RUN | R03/R04/R05/R06/R17 | — | A | B/C | A2/A3 |
| F06-07 | 根据业务规则取消预约，释放未开始且可释放资源。 | C1 | M1-T02/T03/T04 | NOT_STARTED | — | — | NOT RUN | R03/R04/R05/R06/R17 | — | A | B/C | A3 |
| F06-08 | 组合改约，可修改允许变更的任务。 | C1 | M1-T02/T03/T04 | NOT_STARTED | — | — | NOT RUN | R03/R04/R05/R06/R17 | — | A | B/C | A3 |
| F06-09 | 原子改约，失败时原有合法预约不丢失。 | C1 | M1-T02/T03/T04 | NOT_STARTED | — | — | NOT RUN | R03/R04/R05/R06/R17 | — | A | B/C | A3 |
| F06-10 | 已完成、执行中或无需调整的任务不得被错误删除或移动。 | C1 | M1-T02/T03/T04 | NOT_STARTED | — | — | NOT RUN | R03/R04/R05/R06/R17 | — | A | B/C | A3 |
| F06-11 | 重复提交幂等、同键异载荷拒绝。 | C1 | M1-T02/T03/T04 | NOT_STARTED | — | — | NOT RUN | R03/R04/R05/R06/R17 | — | A | B/C | A2/A3 |
| F06-12 | 按业务操作 ID/幂等键查询最终结果。 | C1 | M1-T02/T03/T04 | NOT_STARTED | — | — | NOT RUN | R03/R04/R05/R06/R17 | — | A | B/C | A2/A3 |
| F06-13 | 预约、取消、改约历史查询。 | C1 | M1-T02/T03/T04 | NOT_STARTED | — | — | NOT RUN | R03/R04/R05/R06/R17 | — | A | B/C | A3 |
| F06-14 | 保留变更原因、版本、原计划及新计划审计记录。 | C1 | M1-T02/T03/T04 | NOT_STARTED | — | — | NOT RUN | R03/R04/R05/R06/R17 | — | A | B/C | A3 |
| F07-01 | 候补登记。 | SUPPORT / C1/C4 | M4-T02 | NOT_STARTED | — | — | NOT RUN | R06/R15 | — | A | B/C | A6 |
| F07-02 | 设置可接受日期、时间、资源和最小提前通知时间。 | SUPPORT / C1/C4 | M4-T02 | NOT_STARTED | — | — | NOT RUN | R06/R15 | — | A | B/C | A6 |
| F07-03 | 已有预约申请更早/更合适的时段。 | SUPPORT / C1/C4 | M4-T02 | NOT_STARTED | — | — | NOT RUN | R06/R15 | — | A | B/C | A6 |
| F07-04 | 校验候补资格、当前预约和机构规则。 | SUPPORT / C1/C4 | M4-T02 | NOT_STARTED | — | — | NOT RUN | R06/R15 | — | A | B/C | A6 |
| F07-05 | 按登记顺序及授权优先级排序（DEFAULT）。 | SUPPORT / C1/C4 | M4-T02 | NOT_STARTED | — | — | NOT RUN | R06/R15 | — | A | B/C | A6 |
| F07-06 | 取消、过期、改约等合法资源释放触发匹配。 | SUPPORT / C1/C4 | M4-T02 | NOT_STARTED | — | — | NOT RUN | R06/R15 | — | A | B/C | A6 |
| F07-07 | 校验完整组合计划，不破坏其他检查。 | SUPPORT / C1/C4 | M4-T02 | NOT_STARTED | — | — | NOT RUN | R06/R15 | — | A | B/C | A6 |
| F07-08 | 限时邀请。 | SUPPORT / C1/C4 | M4-T02 | NOT_STARTED | — | — | NOT RUN | R06/R15 | — | A | B/C | A6 |
| F07-09 | DEFAULT 单次有效预留邀请，限制资源占用时间；不得重复预占旧预约区间。 | SUPPORT / C1/C4 | M4-T02 | NOT_STARTED | — | — | NOT RUN | R06/R15 | — | A | B/C | A6 |
| F07-10 | 患者接受后原子预约/改约。 | SUPPORT / C1/C4 | M4-T02 | NOT_STARTED | — | — | NOT RUN | R06/R15 | — | A | B/C | A6 |
| F07-11 | 拒绝邀请、释放临时资源。 | SUPPORT / C1/C4 | M4-T02 | NOT_STARTED | — | — | NOT RUN | R06/R15 | — | A | B/C | A6 |
| F07-12 | 超时后安全回收并递补下一候选。 | SUPPORT / C1/C4 | M4-T02 | NOT_STARTED | — | — | NOT RUN | R06/R15 | — | A | B/C | A6 |
| F07-13 | 改约释放旧资源后继续有界链式匹配。 | SUPPORT / C1/C4 | M4-T02 | NOT_STARTED | — | — | NOT RUN | R06/R15 | — | A | B/C | A6 |
| F07-14 | 主动退出候补，撤销未处理邀请。 | SUPPORT / C1/C4 | M4-T02 | NOT_STARTED | — | — | NOT RUN | R06/R15 | — | A | B/C | A6 |
| F07-15 | 查询登记、匹配、邀请、过期、接受等状态。 | SUPPORT / C1/C4 | M4-T02 | NOT_STARTED | — | — | NOT RUN | R06/R15 | — | A | B/C | A6 |
| F08-01 | 患者签到。 | SUPPORT / C3 | M3-T01 | NOT_STARTED | — | — | NOT RUN | R07/R13 | — | A | B/C | A4 |
| F08-02 | 查询当前与后续任务。 | SUPPORT / C3 | M3-T01 | NOT_STARTED | — | — | NOT RUN | R07/R13 | — | A | B/C | A4 |
| F08-03 | 管理候诊状态。 | SUPPORT / C3 | M3-T01 | NOT_STARTED | — | — | NOT RUN | R07/R13 | — | A | B/C | A4 |
| F08-04 | 工作人员确认开始；再次校验资源实际占用、资质、前置条件及安全状态。 | SUPPORT / C3 | M3-T01 | NOT_STARTED | — | — | NOT RUN | R07/R13 | — | A | B/C | A4 |
| F08-05 | 工作人员确认结束及实际时间，保留已发生事实。 | SUPPORT / C3 | M3-T01 | NOT_STARTED | — | — | NOT RUN | R07/R13 | — | A | B/C | A4 |
| F08-06 | 记录预计与实际耗时。 | SUPPORT / C3 | M3-T01 | NOT_STARTED | — | — | NOT RUN | R07/R13 | — | A | B/C | A4 |
| F08-07 | 显示组合预约的任务级进度。 | SUPPORT / C3 | M3-T01 | NOT_STARTED | — | — | NOT RUN | R07/R13 | — | A | B/C | A4 |
| F08-08 | 检测检查延误或超时。 | SUPPORT / C3 | M3-T01 | NOT_STARTED | — | — | NOT RUN | R07/R13 | — | A | B/C | A4 |
| F08-09 | 判断固定缓冲是否足以吸收延误（DEFAULT）。 | SUPPORT / C3 | M3-T01 | NOT_STARTED | — | — | NOT RUN | R07/R13 | — | A | B/C | A4 |
| F08-10 | 按规则处理迟到，必要时协调。 | SUPPORT / C3 | M3-T01 | NOT_STARTED | — | — | NOT RUN | R07/R13 | — | A | B/C | A4 |
| F08-11 | 按审核后的规则处理未到场，不自动基于预测剥夺预约。 | SUPPORT / C3 | M3-T01 | NOT_STARTED | — | — | NOT RUN | R07/R13 | — | A | B/C | A4 |
| F08-12 | 所有必要检查完成后确认组合履约结束；部分完成需显式表示。 | SUPPORT / C3 | M3-T01 | NOT_STARTED | — | — | NOT RUN | R07/R13 | — | A | B/C | A4 |
| F09-01 | 上报设备故障。 | C3 | M3-T02 | NOT_STARTED | — | — | NOT RUN | R04/R07/R13 | — | A | B/C | A4 |
| F09-02 | 上报人员临时不可用。 | C3 | M3-T02 | NOT_STARTED | — | — | NOT RUN | R04/R07/R13 | — | A | B/C | A4 |
| F09-03 | 自动/人工上报检查超时。 | C3 | M3-T02 | NOT_STARTED | — | — | NOT RUN | R04/R07/R13 | — | A | B/C | A4 |
| F09-04 | 立即阻止异常资源新增分配，不等待求解。 | C3 | M3-T02 | NOT_STARTED | — | — | NOT RUN | R04/R07/R13 | — | A | B/C | A4 |
| F09-05 | 创建事故记录，记录原因、影响时间与版本。 | C3 | M3-T02 | NOT_STARTED | — | — | NOT RUN | R04/R07/R13 | — | A | B/C | A4 |
| F09-06 | 识别直接受影响预约。 | C3 | M3-T02 | NOT_STARTED | — | — | NOT RUN | R04/R07/R13 | — | B | A/C | B4 |
| F09-07 | 沿检查依赖识别间接影响。 | C3 | M3-T02 | NOT_STARTED | — | — | NOT RUN | R04/R07/R13 | — | B | A/C | B4 |
| F09-08 | 分析共享资源冲突及潜在相关预约。 | C3 | M3-T02 | NOT_STARTED | — | — | NOT RUN | R04/R07/R13 | — | B | A/C | B4 |
| F09-09 | 合并重复或紧密相关事故。 | C3 | M3-T02 | NOT_STARTED | — | — | NOT RUN | R04/R07/R13 | — | B | A/C | B4 |
| F09-10 | 协调多个并发事故对同一预约的影响。 | C3 | M3-T02 | NOT_STARTED | — | — | NOT RUN | R04/R07/R13 | — | B | A/C | B4 |
| F09-11 | 经授权确认资源恢复，不能仅因定时器到期而擅自恢复。 | C3 | M3-T02 | NOT_STARTED | — | — | NOT RUN | R04/R07/R13 | — | A | B/C | A4 |
| F09-12 | 查询事故及恢复进度。 | C3 | M3-T02 | NOT_STARTED | — | — | NOT RUN | R04/R07/R13 | — | A | B/C | A4 |
| F10-01 | 事故触发持久化恢复任务。 | C3 | M3-T02/T03 | NOT_STARTED | — | — | NOT RUN | R09/R10/R11 | — | C | A/B | C2 |
| F10-02 | 查询合法替代资源。 | C3 | M3-T02/T03 | NOT_STARTED | — | — | NOT RUN | R09/R10/R11 | — | B | A/C | B4 |
| F10-03 | 优先重排直接受影响任务。 | C3 | M3-T02/T03 | NOT_STARTED | — | — | NOT RUN | R09/R10/R11 | — | B | A/C | B4 |
| F10-04 | 联合纳入受影响的依赖任务。 | C3 | M3-T02/T03 | NOT_STARTED | — | — | NOT RUN | R09/R10/R11 | — | B | A/C | B4 |
| F10-05 | 无解时有界扩张相关预约与时间范围。 | C3 | M3-T02/T03 | NOT_STARTED | — | — | NOT RUN | R09/R10/R11 | — | B | A/C | B4 |
| F10-06 | 保护已开始、已完成及冻结任务。 | C3 | M3-T02/T03 | NOT_STARTED | — | — | NOT RUN | R09/R10/R11 | — | B | A/C | B4 |
| F10-07 | 在保证硬约束和履约优先的前提下最小化调整人数。 | C3 | M3-T02/T03 | NOT_STARTED | — | — | NOT RUN | R09/R10/R11 | — | B | A/C | B5 |
| F10-08 | 减少预约时间偏移。 | C3 | M3-T02/T03 | NOT_STARTED | — | — | NOT RUN | R09/R10/R11 | — | B | A/C | B5 |
| F10-09 | 生成有限个合法恢复候选。 | C3 | M3-T02/T03 | NOT_STARTED | — | — | NOT RUN | R09/R10/R11 | — | B | A/C | B5 |
| F10-10 | 比较恢复数、调整人数、时间偏移及剩余异常。 | C3 | M3-T02/T03 | NOT_STARTED | — | — | NOT RUN | R09/R10/R11 | — | B | A/C | B5 |
| F10-11 | 独立验证新旧计划、资源与依赖约束。 | C3 | M3-T02/T03 | NOT_STARTED | — | — | NOT RUN | R09/R10/R11 | — | B | A/C | B5 |
| F10-12 | 高影响方案提交授权运营审批。 | C3 | M3-T02/T03 | NOT_STARTED | — | — | NOT RUN | R09/R10/R11 | — | A | B/C | A5 |
| F10-13 | 获取必要患者改约确认，不以审批或通知送达代替确认。 | C3 | M3-T02/T03 | NOT_STARTED | — | — | NOT RUN | R09/R10/R11 | — | A | B/C | A5 |
| F10-14 | 方案过期/资源或规则变化后重新验证或计算。 | C3 | M3-T02/T03 | NOT_STARTED | — | — | NOT RUN | R09/R10/R11 | — | B | A/C | B5 |
| F10-15 | 在权威事务内原子发布相关预约变化。 | C3 | M3-T02/T03 | NOT_STARTED | — | — | NOT RUN | R09/R10/R11 | — | A | B/C | A5 |
| F10-16 | 事务提交后产生版本化变更通知。 | C3 | M3-T02/T03 | NOT_STARTED | — | — | NOT RUN | R09/R10/R11 | — | C | A/B | C3 |
| F10-17 | 不可自动解决时转人工，保存已尝试方案与真实状态。 | C3 | M3-T02/T03 | NOT_STARTED | — | — | NOT RUN | R09/R10/R11 | — | A | B/C | A5 |
| F10-18 | 逐项核对恢复、取消、合法人工交接等处置结果后关闭事故。 | C3 | M3-T02/T03 | NOT_STARTED | — | — | NOT RUN | R09/R10/R11 | — | A | B/C | A5 |
| F11-01 | 自然语言智能预约入口。 | C5 | M5-T01 | NOT_STARTED | — | — | NOT RUN | R08/R12 | — | C | A/B | C4 |
| F11-02 | 识别查询、预约、改约、取消等受支持意图。 | C5 | M5-T01 | NOT_STARTED | — | — | NOT RUN | R08/R12 | — | C | A/B | C4 |
| F11-03 | 解析患者已有合法检查任务。 | C5 | M5-T01 | NOT_STARTED | — | — | NOT RUN | R08/R12 | — | C | A/B | C4 |
| F11-04 | 提取日期、时间窗口、截止时间；以机构时区解释。 | C5 | M5-T01 | NOT_STARTED | — | — | NOT RUN | R08/R12 | — | C | A/B | C4 |
| F11-05 | 提取设备、人员偏好。 | C5 | M5-T01 | NOT_STARTED | — | — | NOT RUN | R08/R12 | — | C | A/B | C4 |
| F11-06 | 区分硬约束、软偏好、待确认条件。 | C5 | M5-T01 | NOT_STARTED | — | — | NOT RUN | R08/R12 | — | C | A/B | C4 |
| F11-07 | 表达条件式需求及有序备选条件。 | C5 | M5-T01 | NOT_STARTED | — | — | NOT RUN | R08/R12 | — | C | A/B | C4 |
| F11-08 | 记录约束来源、版本及修改权限。 | C5 | M5-T01 | NOT_STARTED | — | — | NOT RUN | R08/R12 | — | C | A/B | C4 |
| F11-09 | 检测矛盾或不支持的约束。 | C5 | M5-T01 | NOT_STARTED | — | — | NOT RUN | R08/R12 | — | C | A/B | C4 |
| F11-10 | 支持多轮增加、替换、撤销、确认、放宽。 | C5 | M5-T01 | NOT_STARTED | — | — | NOT RUN | R08/R12 | — | C | A/B | C4 |
| F11-11 | 仅澄清影响合法执行的关键歧义。 | C5 | M5-T01 | NOT_STARTED | — | — | NOT RUN | R08/R12 | — | C | A/B | C4 |
| F11-12 | 生成通过 Schema 与业务规则验证的 Constraint IR。 | C5 | M5-T01 | NOT_STARTED | — | — | NOT RUN | R08/R12 | — | C | A/B | C4 |
| F12-01 | 调用授权资源查询工具。 | C5 | M5-T01/T03 | NOT_STARTED | — | — | NOT RUN | R08/R10/R12 | — | C | A/B | C4/C5 |
| F12-02 | 调用组合调度工具，不由 LLM 生成正式时间表。 | C5 | M5-T01/T03 | NOT_STARTED | — | — | NOT RUN | R08/R10/R12 | — | C | A/B | C4/C5 |
| F12-03 | 正确处理可行、已证无解、未知/超时等状态。 | C5 | M5-T01/T03 | NOT_STARTED | — | — | NOT RUN | R08/R10/R12 | — | C | A/B | C4/C5 |
| F12-04 | 基于求解器/确定性冲突诊断结果解释无解。 | C5 | M5-T01/T03 | NOT_STARTED | — | — | NOT RUN | R08/R10/R12 | — | C | A/B | C4/C5 |
| F12-05 | 识别允许讨论的约束，不放宽机构硬规则。 | C5 | M5-T01/T03 | NOT_STARTED | — | — | NOT RUN | R08/R10/R12 | — | C | A/B | C4/C5 |
| F12-06 | 生成可验证的反事实假设。 | C5 | M5-T01/T03 | NOT_STARTED | — | — | NOT RUN | R08/R10/R12 | — | C | A/B | C4/C5 |
| F12-07 | What-if 只读/模拟求解，不写正式预约。 | C5 | M5-T01/T03 | NOT_STARTED | — | — | NOT RUN | R08/R10/R12 | — | C | A/B | C4/C5 |
| F12-08 | 比较经过验证的替代方案。 | C5 | M5-T01/T03 | NOT_STARTED | — | — | NOT RUN | R08/R10/R12 | — | C | A/B | C4/C5 |
| F12-09 | 多轮协商并获得必要确认。 | C5 | M5-T01/T03 | NOT_STARTED | — | — | NOT RUN | R08/R10/R12 | — | C | A/B | C4/C5 |
| F12-10 | 基于真实求解结果解释原因、差异、限制。 | C5 | M5-T01/T03 | NOT_STARTED | — | — | NOT RUN | R08/R10/R12 | — | C | A/B | C4/C5 |
| F12-11 | 用户选择具体方案。 | C5 | M5-T01/T03 | NOT_STARTED | — | — | NOT RUN | R08/R10/R12 | — | C | A/B | C4/C5 |
| F12-12 | 获得授权后通过业务接口执行预占/确认/改约/取消。 | C5 | M5-T01/T03 | NOT_STARTED | — | — | NOT RUN | R08/R10/R12 | — | C | A/B | C5 |
| F12-13 | 查询权威执行结果，未提交不得声称成功。 | C5 | M5-T01/T03 | NOT_STARTED | — | — | NOT RUN | R08/R10/R12 | — | C | A/B | C5 |
| F12-14 | 无解、无进展、预算耗尽、取消等安全终止。 | C5 | M5-T01/T03 | NOT_STARTED | — | — | NOT RUN | R08/R10/R12 | — | C | A/B | C4/C5 |
| F12-15 | 自动化无法完成时提供人工协调入口。 | C5 | M5-T01/T03 | NOT_STARTED | — | — | NOT RUN | R08/R10/R12 | — | C | A/B | C4/C5 |
| F13-01 | 创建隔离的 Agent 会话。 | C4 | M5-T02/T03 | NOT_STARTED | — | — | NOT RUN | R12/R15 | — | C | A/B | C5 |
| F13-02 | 管理独立 Run 与状态。 | C4 | M5-T02/T03 | NOT_STARTED | — | — | NOT RUN | R12/R15 | — | C | A/B | C5 |
| F13-03 | 持久化等待用户确认，不持续占用运行线程。 | C4 | M5-T02/T03 | NOT_STARTED | — | — | NOT RUN | R12/R15 | — | C | A/B | C5 |
| F13-04 | 保存结构化状态、运行事件及 Checkpoint。 | C4 | M5-T02/T03 | NOT_STARTED | — | — | NOT RUN | R12/R15 | — | C | A/B | C5 |
| F13-05 | 中断后从合法恢复点继续。 | C4 | M5-T02/T03 | NOT_STARTED | — | — | NOT RUN | R12/R15 | — | C | A/B | C5 |
| F13-06 | 工具结果未知时查询权威执行记录。 | C4 | M5-T02/T03 | NOT_STARTED | — | — | NOT RUN | R12/R15 | — | C | A/B | C5 |
| F13-07 | 防止重复预约、预占、取消或改约等副作用。 | C4 | M5-T02/T03 | NOT_STARTED | — | — | NOT RUN | R12/R15 | — | C | A/B | C5 |
| F13-08 | 恢复时复核当前资源、规则、权限、记忆和授权。 | C4 | M5-T02/T03 | NOT_STARTED | — | — | NOT RUN | R12/R15 | — | C | A/B | C5 |
| F13-09 | 暂停与继续。 | C4 | M5-T02/T03 | NOT_STARTED | — | — | NOT RUN | R12/R15 | — | C | A/B | C5 |
| F13-10 | 用户取消 Run，停止后续操作，合法释放临时资源；已提交业务不可假装撤销。 | C4 | M5-T02/T03 | NOT_STARTED | — | — | NOT RUN | R12/R15 | — | C | A/B | C5 |
| F13-11 | 保存可观察运行事件、模型请求/响应的脱敏记录、工具结果引用。 | C4 | M5-T02/T03 | NOT_STARTED | — | — | NOT RUN | R12/R15 | — | C | A/B | C5 |
| F13-12 | 强制执行时长、工具/求解/模型次数与 Token 等基本预算。 | C4 | M5-T02/T03 | NOT_STARTED | — | — | NOT RUN | R12/R15 | — | C | A/B | C5 |
| F14-01 | 当前任务结构化工作记忆。 | SUPPORT / C5 | M5-T02/T03 | NOT_STARTED | — | — | NOT RUN | R12/R15 | — | C | A/B | C6 |
| F14-02 | 记录已尝试约束组合与求解结果。 | SUPPORT / C5 | M5-T02/T03 | NOT_STARTED | — | — | NOT RUN | R12/R15 | — | C | A/B | C6 |
| F14-03 | 多轮上下文一致性管理。 | SUPPORT / C5 | M5-T02/T03 | NOT_STARTED | — | — | NOT RUN | R12/R15 | — | C | A/B | C6 |
| F14-04 | 有界历史摘要，硬约束、审批、工具回执不得因压缩丢失。 | SUPPORT / C5 | M5-T02/T03 | NOT_STARTED | — | — | NOT RUN | R12/R15 | — | C | A/B | C6 |
| F14-05 | 经用户明确授权保存非临床长期预约偏好。 | SUPPORT / C5 | M5-T02/T03 | NOT_STARTED | — | — | NOT RUN | R12/R15 | — | C | A/B | C6 |
| F14-06 | 当前明确约束优先于历史偏好。 | SUPPORT / C5 | M5-T02/T03 | NOT_STARTED | — | — | NOT RUN | R12/R15 | — | C | A/B | C6 |
| F14-07 | 偏好修改、撤销、删除/停止使用。 | SUPPORT / C5 | M5-T02/T03 | NOT_STARTED | — | — | NOT RUN | R12/R15 | — | C | A/B | C6 |
| F14-08 | 恢复及读取时复核版本和授权，防止旧快照重新注入撤销记忆。 | SUPPORT / C5 | M5-T02/T03 | NOT_STARTED | — | — | NOT RUN | R12/R15 | — | C | A/B | C6 |
| F15-01 | 创建候补、重排、通知等持久化异步任务。 | C4 | M1-T02（基础）；M4-T01 | NOT_STARTED | — | — | NOT RUN | R12/R15/R16 | — | C | A/B | C1/C2 |
| F15-02 | 持久化定时任务与扫描补偿。 | C4 | M1-T02（基础）；M4-T01 | NOT_STARTED | — | — | NOT RUN | R12/R15/R16 | — | C | A/B | C1/C2 |
| F15-03 | 任务优先级与有界并发。 | C4 | M1-T02（基础）；M4-T01 | NOT_STARTED | — | — | NOT RUN | R12/R15/R16 | — | C | A/B | C1/C2 |
| F15-04 | 查询等待、运行、成功、失败等任务状态。 | C4 | M1-T02（基础）；M4-T01 | NOT_STARTED | — | — | NOT RUN | R12/R15/R16 | — | C | A/B | C1/C2 |
| F15-05 | 超时、租约过期任务接管。 | C4 | M1-T02（基础）；M4-T01 | NOT_STARTED | — | — | NOT RUN | R12/R15/R16 | — | C | A/B | C1/C2 |
| F15-06 | 分类失败、有限重试与退避。 | C4 | M1-T02（基础）；M4-T01 | NOT_STARTED | — | — | NOT RUN | R12/R15/R16 | — | C | A/B | C1/C2 |
| F15-07 | Worker 崩溃后的安全恢复。 | C4 | M1-T02（基础）；M4-T01 | NOT_STARTED | — | — | NOT RUN | R12/R15/R16 | — | C | A/B | C1/C2 |
| F15-08 | 取消已失效任务，拦截旧执行者提交。 | C4 | M1-T02（基础）；M4-T01 | NOT_STARTED | — | — | NOT RUN | R12/R15/R16 | — | C | A/B | C1/C2 |
| F15-09 | 重复事件幂等消费。 | C4 | M1-T02（基础）；M4-T01 | NOT_STARTED | — | — | NOT RUN | R12/R15/R16 | — | C | A/B | C1 |
| F15-10 | 乱序事件、缺失版本及投影重建。 | C4 | M1-T02（基础）；M4-T01 | NOT_STARTED | — | — | NOT RUN | R12/R15/R16 | — | B | A/C | B2 |
| F15-11 | 持久化失败任务/死信与原因。 | C4 | M1-T02（基础）；M4-T01 | NOT_STARTED | — | — | NOT RUN | R12/R15/R16 | — | C | A/B | C1/C2 |
| F15-12 | 授权人工重试；重试前复核业务状态。 | C4 | M1-T02（基础）；M4-T01 | NOT_STARTED | — | — | NOT RUN | R12/R15/R16 | — | C | A/B | C1/C2 |
| F16-01 | 预约成功通知（仅提交后）。 | SUPPORT / C4 | M4-T03 | NOT_STARTED | — | — | NOT RUN | R15 | — | C | A/B | C3 |
| F16-02 | 取消通知。 | SUPPORT / C4 | M4-T03 | NOT_STARTED | — | — | NOT RUN | R15 | — | C | A/B | C3 |
| F16-03 | 改期通知，包含最新合法方案。 | SUPPORT / C4 | M4-T03 | NOT_STARTED | — | — | NOT RUN | R15 | — | C | A/B | C3 |
| F16-04 | 候补邀请通知。 | SUPPORT / C4 | M4-T03 | NOT_STARTED | — | — | NOT RUN | R15 | — | C | A/B | C3 |
| F16-05 | 候补邀请过期通知。 | SUPPORT / C4 | M4-T03 | NOT_STARTED | — | — | NOT RUN | R15 | — | C | A/B | C3 |
| F16-06 | 检查延误及预计时间变化通知。 | SUPPORT / C4 | M4-T03 | NOT_STARTED | — | — | NOT RUN | R15 | — | C | A/B | C3 |
| F16-07 | 异常恢复结果通知。 | SUPPORT / C4 | M4-T03 | NOT_STARTED | — | — | NOT RUN | R15 | — | C | A/B | C3 |
| F16-08 | 站内通知中心、未读/历史查询；默认站内消息即可，可选模拟邮件。 | SUPPORT / C4 | M4-T03 | NOT_STARTED | — | — | NOT RUN | R15 | — | C | A/B | C3 |
| F16-09 | 有界发送重试，处理外部发送结果未知。 | SUPPORT / C4 | M4-T03 | NOT_STARTED | — | — | NOT RUN | R15 | — | C | A/B | C3 |
| F16-10 | 正式发送前校验预约版本；已发送旧通知需要纠正而不是删除事实。 | SUPPORT / C4 | M4-T03 | NOT_STARTED | — | — | NOT RUN | R15 | — | C | A/B | C3 |
| F16-11 | 预约求解进度 SSE。 | SUPPORT / C4 | M4-T03 | NOT_STARTED | — | — | NOT RUN | R15 | — | C | A/B | C3 |
| F16-12 | Agent 运行进度 SSE。 | SUPPORT / C4 | M4-T03 | NOT_STARTED | — | — | NOT RUN | R15 | — | C | A/B | C3 |
| F16-13 | 事故重排进度 SSE。 | SUPPORT / C4 | M4-T03 | NOT_STARTED | — | — | NOT RUN | R15 | — | C | A/B | C3 |
| F16-14 | 断线补发或快照恢复，权限复核。 | SUPPORT / C4 | M4-T03 | NOT_STARTED | — | — | NOT RUN | R15 | — | C | A/B | C3 |
| F17-01 | 高影响操作审批申请。 | SUPPORT / C4 | M3-T03；M4-T03 | NOT_STARTED | — | — | NOT RUN | R10/R11/R15 | — | A | B/C | A5 |
| F17-02 | 审批绑定具体方案、摘要、版本和影响对象。 | SUPPORT / C4 | M3-T03；M4-T03 | NOT_STARTED | — | — | NOT RUN | R10/R11/R15 | — | A | B/C | A5 |
| F17-03 | 通过、拒绝、撤销。 | SUPPORT / C4 | M3-T03；M4-T03 | NOT_STARTED | — | — | NOT RUN | R10/R11/R15 | — | A | B/C | A5 |
| F17-04 | 审批有效期。 | SUPPORT / C4 | M3-T03；M4-T03 | NOT_STARTED | — | — | NOT RUN | R10/R11/R15 | — | A | B/C | A5 |
| F17-05 | 执行前复核授权与资源状态，变更内容需重新确认。 | SUPPORT / C4 | M3-T03；M4-T03 | NOT_STARTED | — | — | NOT RUN | R10/R11/R15 | — | A | B/C | A5 |
| F17-06 | 自动化失败时创建异常工单。 | SUPPORT / C4 | M3-T03；M4-T03 | NOT_STARTED | — | — | NOT RUN | R10/R11/R15 | — | A | B/C | A5 |
| F17-07 | 分配至有权运营人员。 | SUPPORT / C4 | M3-T03；M4-T03 | NOT_STARTED | — | — | NOT RUN | R10/R11/R15 | — | A | B/C | A5 |
| F17-08 | 人工协调无解、拒绝改约等问题。 | SUPPORT / C4 | M3-T03；M4-T03 | NOT_STARTED | — | — | NOT RUN | R10/R11/R15 | — | A | B/C | A5 |
| F17-09 | 人工处理后通过受控接口恢复合法任务。 | SUPPORT / C4 | M3-T03；M4-T03 | NOT_STARTED | — | — | NOT RUN | R10/R11/R15 | — | A | B/C | A5 |
| F17-10 | 核对业务事实后关闭工单。 | SUPPORT / C4 | M3-T03；M4-T03 | NOT_STARTED | — | — | NOT RUN | R10/R11/R15 | — | A | B/C | A5 |
| F17-11 | 审批及工单历史。 | SUPPORT / C4 | M3-T03；M4-T03 | NOT_STARTED | — | — | NOT RUN | R10/R11/R15 | — | A | B/C | A5 |
| F18-01 | 服务端认证与会话失效。 | MUST SUPPORT | M1-T01 起；M5-T03；M6-T01 | NOT_STARTED | — | — | NOT RUN | R10/R12/R15/R16 | — | A | B/C | A1/A7 |
| F18-02 | RBAC 与职责范围授权。 | MUST SUPPORT | M1-T01 起；M5-T03；M6-T01 | NOT_STARTED | — | — | NOT RUN | R10/R12/R15/R16 | — | A | B/C | A1/A7 |
| F18-03 | 对象级权限控制，防止 IDOR/BOLA。 | MUST SUPPORT | M1-T01 起；M5-T03；M6-T01 | NOT_STARTED | — | — | NOT RUN | R10/R12/R15/R16 | — | A | B/C | A1/A7 |
| F18-04 | 机构/租户隔离，覆盖数据、缓存、消息及后台任务。 | MUST SUPPORT | M1-T01 起；M5-T03；M6-T01 | NOT_STARTED | — | — | NOT RUN | R10/R12/R15/R16 | — | A | B/C | A1/A7 |
| F18-05 | Agent Run、会话、Memory 隔离。 | MUST SUPPORT | M1-T01 起；M5-T03；M6-T01 | NOT_STARTED | — | — | NOT RUN | R10/R12/R15/R16 | — | C | A/B | C7 |
| F18-06 | 每个 Agent 工具调用重新验证授权与参数。 | MUST SUPPORT | M1-T01 起；M5-T03；M6-T01 | NOT_STARTED | — | — | NOT RUN | R10/R12/R15/R16 | — | C | A/B | C7 |
| F18-07 | 数据最小化、脱敏、日志安全。 | MUST SUPPORT | M1-T01 起；M5-T03；M6-T01 | NOT_STARTED | — | — | NOT RUN | R10/R12/R15/R16 | — | A | B/C | A1/A7 |
| F18-08 | 正式业务写操作确认、高影响审批。 | MUST SUPPORT | M1-T01 起；M5-T03；M6-T01 | NOT_STARTED | — | — | NOT RUN | R10/R12/R15/R16 | — | A | B/C | A1/A7 |
| F18-09 | 多层 Prompt 注入防护，模型不能决定权限。 | MUST SUPPORT | M1-T01 起；M5-T03；M6-T01 | NOT_STARTED | — | — | NOT RUN | R10/R12/R15/R16 | — | C | A/B | C7 |
| F18-10 | 业务与安全操作审计。 | MUST SUPPORT | M1-T01 起；M5-T03；M6-T01 | NOT_STARTED | — | — | NOT RUN | R10/R12/R15/R16 | — | A | B/C | A1/A7 |
| F19-01 | 用户/操作级限流。 | MUST SUPPORT | M1-T02 起；M2-T02；M5-T02；M6-T02 | NOT_STARTED | — | — | NOT RUN | R08/R16/R18 | — | A | B/C | A7 |
| F19-02 | 机构级流量及计算配额。 | MUST SUPPORT | M1-T02 起；M2-T02；M5-T02；M6-T02 | NOT_STARTED | — | — | NOT RUN | R08/R16/R18 | — | A | B/C | A7 |
| F19-03 | 有效 Hold 数量限制，权威校验。 | MUST SUPPORT | M1-T02 起；M2-T02；M5-T02；M6-T02 | NOT_STARTED | — | — | NOT RUN | R08/R16/R18 | — | A | B/C | A7 |
| F19-04 | 反复预占不确认行为治理、冷却和人工入口。 | MUST SUPPORT | M1-T02 起；M2-T02；M5-T02；M6-T02 | NOT_STARTED | — | — | NOT RUN | R08/R16/R18 | — | A | B/C | A7 |
| F19-05 | 求解 Worker 有界并发、队列及超时。 | MUST SUPPORT | M1-T02 起；M2-T02；M5-T02；M6-T02 | NOT_STARTED | — | — | NOT RUN | R08/R16/R18 | — | B | A/C | B6 |
| F19-06 | Agent Run 并发限制及预算。 | MUST SUPPORT | M1-T02 起；M2-T02；M5-T02；M6-T02 | NOT_STARTED | — | — | NOT RUN | R08/R16/R18 | — | C | A/B | C7 |
| F19-07 | 预约确认、取消、资源安全更新等关键链路资源保障。 | MUST SUPPORT | M1-T02 起；M2-T02；M5-T02；M6-T02 | NOT_STARTED | — | — | NOT RUN | R08/R16/R18 | — | A | B/C | A7 |
| F19-08 | 非核心查询、实验等过载降级。 | MUST SUPPORT | M1-T02 起；M2-T02；M5-T02；M6-T02 | NOT_STARTED | — | — | NOT RUN | R08/R16/R18 | — | A | B/C | A7 |
| F19-09 | 模型故障熔断；结构化预约入口独立可用。 | MUST SUPPORT | M1-T02 起；M2-T02；M5-T02；M6-T02 | NOT_STARTED | — | — | NOT RUN | R08/R16/R18 | — | C | A/B | C7 |
| F19-10 | 缓存/MQ 故障降级，权威数据库不可用时写入安全失败。 | MUST SUPPORT | M1-T02 起；M2-T02；M5-T02；M6-T02 | NOT_STARTED | — | — | NOT RUN | R08/R16/R18 | — | A | B/C | A7 |
| F20-01 | 核心组件健康检查。 | SUPPORT | 各切片基础；M6-T02 | NOT_STARTED | — | — | NOT RUN | R15/R18 | — | C | A/B | C7 |
| F20-02 | 任务队列、失败任务、积压监控。 | SUPPORT | 各切片基础；M6-T02 | NOT_STARTED | — | — | NOT RUN | R15/R18 | — | C | A/B | C7 |
| F20-03 | 预约链路 Trace。 | SUPPORT | 各切片基础；M6-T02 | NOT_STARTED | — | — | NOT RUN | R15/R18 | — | C | A/B | C7 |
| F20-04 | 候选过滤、求解、验证及提交链路 Trace。 | SUPPORT | 各切片基础；M6-T02 | NOT_STARTED | — | — | NOT RUN | R15/R18 | — | C | A/B | C7 |
| F20-05 | Agent 模型/工具调用及任务结果 Trace。 | SUPPORT | 各切片基础；M6-T02 | NOT_STARTED | — | — | NOT RUN | R15/R18 | — | C | A/B | C7 |
| F20-06 | 结构化业务异常日志查询。 | SUPPORT | 各切片基础；M6-T02 | NOT_STARTED | — | — | NOT RUN | R15/R18 | — | C | A/B | C7 |
| F20-07 | 延迟、吞吐、资源消耗基础监控。 | SUPPORT | 各切片基础；M6-T02 | NOT_STARTED | — | — | NOT RUN | R15/R18 | — | C | A/B | C7 |
| F20-08 | 安全审计查询（授权范围内）。 | SUPPORT | 各切片基础；M6-T02 | NOT_STARTED | — | — | NOT RUN | R15/R18 | — | A | B/C | A7 |
| F21-01 | 合成机构、科室。 | MUST / 全 CORE | M1-T04 起逐切片；M7-T01 | NOT_STARTED | — | — | NOT RUN | R14/R18 | — | A | B/C | A1 |
| F21-02 | 合成资源、排班、资质及兼容关系。 | MUST / 全 CORE | M1-T04 起逐切片；M7-T01 | NOT_STARTED | — | — | NOT RUN | R14/R18 | — | A | B/C | A1 |
| F21-03 | 合成患者、检查组合与偏好。 | MUST / 全 CORE | M1-T04 起逐切片；M7-T01 | NOT_STARTED | — | — | NOT RUN | R14/R18 | — | A | B/C | A1 |
| F21-04 | 预约请求/流量模拟；与真实并发压测区分。 | MUST / 全 CORE | M1-T04 起逐切片；M7-T01 | NOT_STARTED | — | — | NOT RUN | R14/R18 | — | A | B/C | A1/A7 |
| F21-05 | 取消模拟。 | MUST / 全 CORE | M1-T04 起逐切片；M7-T01 | NOT_STARTED | — | — | NOT RUN | R14/R18 | — | A | B/C | A1/A7 |
| F21-06 | 迟到与未到场模拟（非预测模型）。 | MUST / 全 CORE | M1-T04 起逐切片；M7-T01 | NOT_STARTED | — | — | NOT RUN | R14/R18 | — | A | B/C | A1/A7 |
| F21-07 | 检查耗时波动模拟。 | MUST / 全 CORE | M1-T04 起逐切片；M7-T01 | NOT_STARTED | — | — | NOT RUN | R14/R18 | — | B | A/C | B6 |
| F21-08 | 设备故障、恢复事件模拟。 | MUST / 全 CORE | M1-T04 起逐切片；M7-T01 | NOT_STARTED | — | — | NOT RUN | R14/R18 | — | B | A/C | B6 |
| F21-09 | 人员不可用事件模拟。 | MUST / 全 CORE | M1-T04 起逐切片；M7-T01 | NOT_STARTED | — | — | NOT RUN | R14/R18 | — | B | A/C | B6 |
| F21-10 | 候补接受、拒绝、超时行为模拟。 | MUST / 全 CORE | M1-T04 起逐切片；M7-T01 | NOT_STARTED | — | — | NOT RUN | R14/R18 | — | A | B/C | A6 |
| F21-11 | 虚拟时间推进，快速重放业务周期。 | MUST / 全 CORE | M1-T04 起逐切片；M7-T01 | NOT_STARTED | — | — | NOT RUN | R14/R18 | — | B | A/C | B6 |
| F21-12 | 固定 seed、输入事件与策略版本，重现实验。 | MUST / 全 CORE | M1-T04 起逐切片；M7-T01 | NOT_STARTED | — | — | NOT RUN | R14/R18 | — | B | A/C | B6 |
| F22-01 | 预约一致性及数据库不变量检查。 | MUST / 全 CORE | M1-T04 起逐切片；M5-T03；M7-T01 | NOT_STARTED | — | — | NOT RUN | R08/R14/R18 | — | A | B/C | A7 |
| F22-02 | 真实 HTTP/事务并发压测。 | MUST / 全 CORE | M1-T04 起逐切片；M5-T03；M7-T01 | NOT_STARTED | — | — | NOT RUN | R08/R14/R18 | — | A | B/C | A7 |
| F22-03 | SQL、BitSet、Bitmap 等查询性能对照。 | MUST / 全 CORE | M1-T04 起逐切片；M5-T03；M7-T01 | NOT_STARTED | — | — | NOT RUN | R08/R14/R18 | — | B | A/C | B6 |
| F22-04 | 独立预约、贪心、CP-SAT 调度对照。 | MUST / 全 CORE | M1-T04 起逐切片；M5-T03；M7-T01 | NOT_STARTED | — | — | NOT RUN | R08/R14/R18 | — | B | A/C | B6 |
| F22-05 | 全量、直接范围、局部扩张重排对照。 | MUST / 全 CORE | M1-T04 起逐切片；M5-T03；M7-T01 | NOT_STARTED | — | — | NOT RUN | R08/R14/R18 | — | B | A/C | B6 |
| F22-06 | FIFO/条件匹配、链式释放的候补评测。 | MUST / 全 CORE | M1-T04 起逐切片；M5-T03；M7-T01 | NOT_STARTED | — | — | NOT RUN | R08/R14/R18 | — | A | B/C | A6 |
| F22-07 | MQ、Worker、定时器及任务故障注入。 | MUST / 全 CORE | M1-T04 起逐切片；M5-T03；M7-T01 | NOT_STARTED | — | — | NOT RUN | R08/R14/R18 | — | C | A/B | C7 |
| F22-08 | Agent Golden Dataset，具有明确初始状态与预期结果。 | MUST / 全 CORE | M1-T04 起逐切片；M5-T03；M7-T01 | NOT_STARTED | — | — | NOT RUN | R08/R14/R18 | — | C | A/B | C8 |
| F22-09 | 约束提取及多轮修改评测。 | MUST / 全 CORE | M1-T04 起逐切片；M5-T03；M7-T01 | NOT_STARTED | — | — | NOT RUN | R08/R14/R18 | — | C | A/B | C8 |
| F22-10 | 无解调查、反事实及协商评测。 | MUST / 全 CORE | M1-T04 起逐切片；M5-T03；M7-T01 | NOT_STARTED | — | — | NOT RUN | R08/R14/R18 | — | C | A/B | C8 |
| F22-11 | Agent 中断恢复、结果未知与副作用评测。 | MUST / 全 CORE | M1-T04 起逐切片；M5-T03；M7-T01 | NOT_STARTED | — | — | NOT RUN | R08/R14/R18 | — | C | A/B | C8 |
| F22-12 | 跨租户、越权、注入攻击、预算及安全评测。 | MUST / 全 CORE | M1-T04 起逐切片；M5-T03；M7-T01 | NOT_STARTED | — | — | NOT RUN | R08/R14/R18 | — | A | B/C | A7 |
| F22-13 | 独立业务 Verifier 与终态检查。 | MUST / 全 CORE | M1-T04 起逐切片；M5-T03；M7-T01 | NOT_STARTED | — | — | NOT RUN | R08/R14/R18 | — | B | A/C | B6 |
| F22-14 | 保存原始结果、运行环境、实验结论及可复现命令。 | MUST / 全 CORE | M1-T04 起逐切片；M5-T03；M7-T01 | NOT_STARTED | — | — | NOT RUN | R08/R14/R18 | — | C | A/B | C8 |
