# MedSlot 架构与模块依赖

日期：2026-12-08。当前只有规格和规划文档，以下架构是交付书 §5 的拟定落实方案，尚未实现；核心 DEFAULT 见 [ADR](adr/README.md)，状态均为 PROPOSED。后端业务深度、三执行 Agent 与契约分工见[开发手册](DEVELOPMENT_HANDBOOK.md)。Docker 优先已明确，其余 DEFAULT 未一揽子批准。

## 1. 应用和数据权威

拟定三个运行进程：Java Server 提供认证、权威业务用例、Job Coordinator 和 SSE；Java Worker 执行有界 CPU 求解、投影、候补和异步任务；Python Agent 执行约束编译、协商、语义状态恢复。当前先完成全部后端，以 API/SSE/脚本及权威终态验收；前端后续安排，不选择技术栈或实现页面。

所有正式业务写入走 Java 同一用例/事务闸门。Worker 可共享 Java 库，跨进程提交优先使用受认证的 Server 内部接口；不能用 Worker Mapper 绕过应用用例。Python 通过授权工具调用 Java，只能持久化自己拥有的 Agent 状态。

| 数据/组件 | 所有者与边界 |
|---|---|
| 机构、身份、资源、规则、任务单、Plan/Hold、预约、配额、实际使用、审批 | Java + PostgreSQL 权威 |
| Job/attempt/lease/fencing、Outbox/Inbox、业务回执、关键通知和 stream | Java + PostgreSQL 权威；租约不是业务资源锁 |
| AgentRun、Constraint IR、Transcript、Tool Ledger、Checkpoint、偏好 | Python 语义所有权；独立 schema/最小权限账号方案待确认；禁止直接写 Java 业务表 |
| Redis/JVM 缓存 | 可重建读模型和限流辅助；不得成为资源承诺或租户授权依据 |
| RabbitMQ | 至少一次投递/唤醒；任务事实仍在数据库；持久扫描可补漏 |
| Solver/Verifier | 求解器给候选，独立校验给 violations；正式提交再次验证当前权威状态 |

## 2. 目标目录（随真实实现创建）

```text
MedSlot/
  AGENTS.md
  README.md
  docs/
    PROJECT_SPEC.md                  # M0-T04 迁移后唯一交付书
    DEVELOPMENT_HANDBOOK.md          # 业务/技术深度、分工与交接门禁
    M0_REVIEW.md
    ARCHITECTURE.md
    DEVELOPMENT_PLAN.md
    EVALUATION_PLAN.md
    PROGRESS.md
    ENGINEERING_JOURNAL.md
    adr/ domain/ api/ progress/ experiments/ learning/
  backend/
    pom.xml                         # 拟用 Maven 聚合与统一版本；尚未创建
    medslot-domain/                  # 纯 Java 领域对象、区间、规则和独立校验
    medslot-application/             # 用例、事务边界、业务端口、授权策略
    medslot-infrastructure/          # SQL/Redis/MQ 适配、迁移、领域端口实现
    medslot-server/                  # HTTP/Auth/内部工具/Job API/SSE 及装配
    medslot-worker/                  # Job 处理器、CP-SAT 适配、后台装配
    medslot-bench/                   # 独立实验，不参与正式业务部署
  agent/
    pyproject.toml                  # 依赖锁定方式在 M0-T07 核验后确定
    medslot_agent/
      runtime/ constraints/ tools/ memory/
    tests/
  web/                              # 后端完成后再安排，当前不创建/开发
  simulator/                        # seed、虚拟时间、事件轨迹
  eval/                             # Cases、状态化终态检查、模型实验
  tests/e2e/                        # 跨进程、故障和联合验收
  deploy/                           # Compose、观测和可选 SSE 代理
  scripts/                          # 无敏感信息的核验/演示/压测脚本
  .env.example
```

目录不是本轮生成清单。M0 先创建能构建、健康检查和依赖冒烟的 Server；domain/application/infrastructure 在 M1 出现真实职责时创建；Worker 在 M2 需要 CPU 隔离时建立；Bench 随首个可运行基线建立。Agent 服务及实验目录随切片创建；Web 留待后端之后，不以空包数量作为进度。

## 3. Java 编译依赖与业务分包

箭头表示“编译依赖”，不是调用时间顺序。

```mermaid
flowchart TD
    App[application] --> Domain[domain]
    Infra[infrastructure] --> App
    Infra --> Domain
    Server[server 装配入口] --> App
    Server --> Infra
    Worker[worker 装配入口及 solver 适配] --> App
    Worker --> Infra
    Bench[bench 独立实验] --> App
    Bench --> Infra
```

domain 不依赖 Spring、SQL、Redis、MQ 或 OR-Tools。application 定义仓储、时钟/快照、求解提交等端口，不依赖 infrastructure。Server/Worker 是装配入口，禁止互相编译依赖。Verifier 使用领域数据和独立检查逻辑，不能依赖求解器模型构建或把 FEASIBLE 当作合法性证明。

在每层内按业务语义分包：identity、catalog（资源/规则/任务单）、reservation、availability、scheduling、fulfillment、incident、workflow、waitlist、notification、approval。它们不是独立 Maven 模块或微服务。C1 涉及多个资源时由一个 application 用例管理单库事务，不拆成远程资源服务。

拟在真实模块出现后以构建检查/架构规则验证无循环、domain 无框架依赖、Solver 与 Verifier 分离。通用公共包只收确实共享的窄类型，避免建立全项目互相依赖的 common 框架。

## 4. 交易链路

```mermaid
sequenceDiagram
    participant U as 患者或授权工具
    participant S as Java Server
    participant W as Solver Worker
    participant DB as PostgreSQL
    U->>S: 任务单和约束
    S->>DB: 读取短一致快照
    S->>W: 快照、范围、预算（事务外）
    W->>W: 求解和独立验证
    W-->>S: 不可变 Plan、digest、状态及范围
    U->>S: 选择 Plan 并请求 Hold
    S->>DB: 短事务：授权、锁、规则/冲突/配额、Hold、回执、Outbox
    DB-->>S: Commit
    U->>S: 确认具体 Hold
    S->>DB: 短事务：锁后时钟、状态/授权/当前硬约束、确认、回执、Outbox
    DB-->>S: Commit
    S-->>U: 权威业务结果
```

M1 允许使用确定性候选 fixture 驱动交易测试；不是模拟数据库，也不是完整 F05 自动调度交付。M2 接入自动求解。求解、LLM、MQ 网络确认都在正式资源写事务之外。

## 5. 事故、执行权和故障边界

停机事务先锁定资源并更新不可用状态、事故和 Outbox，新分配立即阻断；随后异步识别直接/依赖影响、局部扩张和求解。等待审批/同意期间释放执行资源和数据库事务。正式提交同时复核事故代次、所有对象版本、冻结状态、当前使用、Plan/digest 与必要授权，在有界单库批次内替换。

计划 allocation 与实际 usage 分开；实际开始要防止独占资源同时服务两任务，完成事实不受普通取消或恢复覆盖。具体锁顺序与表约束在 [ADR-002](adr/ADR-002-commit-protocol.md) 和 M1/M3 迁移中落实。

Outbox 与业务写同事务；Inbox 与本地受保护副作用同事务；ACK 在提交后。Job Coordinator 分配 lease/token，Worker 和 Agent 的旧代次都必须在状态写与业务提交边界被拦截。Checkpoint 不代替 Java 回执，未知结果先查 operation key。详见 [ADR-006](adr/ADR-006-durable-jobs.md)、[ADR-007](adr/ADR-007-agent-boundary.md)。

Redis 故障有界 SQL 回源，MQ 故障依靠 Outbox 和扫描，数据库故障写入明确失败，Agent 故障保留结构化入口，SSE 断线重放或快照恢复。不能把进度、缓存或模型回答作为成功凭据。

## 6. 契约和部署演进

OpenAPI、事件/工具 JSON Schema 随首个实际接口生成并有契约测试；本轮不复制交付书所有示例路径建立空实现。契约统一租户可信身份、幂等键与请求摘要、expectedVersion、Plan digest、执行 token（仅服务端）、错误码、完整性/UNKNOWN 和 trace ID。

Compose 后端部署最终包含 Server、Worker、Agent、PostgreSQL、Redis、RabbitMQ 和必要观测；开发/测试优先 Docker 专用依赖，不默认复用 WSL 既有数据库，CI 使用隔离测试容器。MySQL 只在实验 profile 中启动。没有 K8s、外部医疗系统、RAG、动态 MCP 或产品多 Agent 组件。三个研发窗口按手册的业务子包分工，不增加运行时组件。版本和资源限制未实测，均待 M0-T07/T08 确定；需手动配置时停止相关执行并反馈。
