# MedSlot

2026-12-29 D-M10-02：V62运行观测后端已通过定向真实验证，新增同租户ADMIN的`GET /api/tenants/{tenantId}/operations/summary`和`/events`，三态契约101/139、108/148、114/154。identity默认采集最小枚举/关联样本，24小时保留；`medslot.observation.enabled=false`关闭本批采集及两个入口，`medslot.observation.writer.enabled=false`仅关闭自动刷写。观测有界可丢，故障不影响正式业务，不替代安全审计。[复验、Schema及B/C交接](docs/验证记录/D-M10-02-安全审计与运行观测.md)。模块10教材/前端未完成。

2026-12-29 D-M10-01：核心交易过载保护后端切片已验证。identity服务默认DB许可32/关键保留4；F19配额复用MEDSLOT_REDIS_URI（也可medslot.overload.redis.uri），未配置或故障时明确采用有界本机降级。高成本入口可429/503，已有确认、取消和安全停用保留资源；本人反复预占冷却由PG权威判断。[运行参数、真实证据与限制](docs/验证记录/D-M10-01-核心交易过载保护与预占冷却.md)。无新迁移或路由，模块10教材/前端未完成。

学习资料（2026-12-17）：从[十一模块教学导航](docs/项目学习/文档导航.md)进入，模块1～4教材已齐；篇数不代表业务全验收。下文较早批次的能力限制按当时记录理解，当前事实以任务/证据与正式教材注明日期为准。

医疗检查多资源协同预约与动态履约平台，以 Java 权威业务服务为主，单领域 Agent 为辅。围绕多资源原子预约、时间索引、组合调度与最小扰动恢复、可靠工作流、求解器增强型 Agent 五个核心主题，交付同一个完整产品。

## 当前状态
2026-12-28 D-M09-02：V61提供普通预约可选X-Progress-Id与事故重排SSE恢复、同租户ADMIN通知失败查询及单次安全重排，已完成必要真实验证。保留同步预约和原Job协议；medslot.progress-retry.enabled=false可关闭四个新入口并拒绝新进度头，不删除历史。同步进程死亡仅恢复已提交进度并收口INTERRUPTED，不自动续算。实际契约与复验见[本批记录](docs/验证记录/D-M09-02-预约与重排进度恢复及通知失败处置.md)，当前接口可交接，教材/前端待后续整合。

2026-12-28 D-M09-01：患者站内通知后端已通过必要真实PG/HTTP/MQ验证，提供本人查询、历史/未读、首次已读及旧消息纠正。identity profile默认启动通知Worker；MEDSLOT_MQ_PORT=45672，MQ凭证缺失时保留PG扫描补偿，可用medslot.notice.worker.enabled=false关闭。需要V60；安全边界、复验命令和未测分支见[本批记录](docs/验证记录/D-M09-01-患者站内通知与过期纠正.md)。教材/前端与模块9其余批次尚未完成，以下旧状态按当时理解。


2026-12-11按11个业务模块调整为A/D后端、B文档、C Vue前端。当前A负责补齐机构与用户，D负责医疗资源与检查规则；B依据已实现验证的后端发布接口/教学，C据可联调文档逐功能接入，前端简单可运行。已有代码/算法/测试保留，五张核心深度不变。

已有真实数据库/身份/部分资源管理、精确时间与有限调度算法、Outbox/Inbox/timer等局部实现；完整预约/恢复/产品Agent未交付，OR-Tools原生加载仍需处理。最新状态及四份任务清单从文档入口查看。依赖按需使用，不做全环境预检，不将规划当成果。
## 文档入口

[文档总导航](docs/文档导航.md)：交付书、开发手册、A/B/C具体任务、项目设计、教学和真实验证证据。

## 启动和测试

要求JDK21，项目Wrapper固定Maven3.9.9，先核对 `./backend/mvnw.cmd --version`（本机显式JDK选择见启动交接§2）。从仓库根运行：

```powershell
./backend/mvnw.cmd -B -ntp -f backend/pom.xml verify
java -jar backend/medslot-server/target/medslot-server-0.0.1-SNAPSHOT.jar
```

另一终端 `Invoke-RestMethod http://127.0.0.1:8080/actuator/health`，应返回status=UP；Ctrl+C停止。自动独立启动/探针检查用 `./scripts/Test-ServerSmoke.ps1`（随机端口、清理自身进程）。仅Server测试：`./backend/mvnw.cmd -B -ntp -f backend/pom.xml -pl medslot-server test`。默认仅监听127.0.0.1，SERVER_PORT/SERVER_ADDRESS可覆盖；无DB/MQ/模型依赖，UP不证明预约或外部组件可用。

[后端目录/包名和B/C测试接入](backend/README.md)、[基础设施验证记录](docs/验证记录/A0-S03-服务启动验证.md)、[真实验证报告](docs/验证记录/A0-S03-服务启动验证.md)。本轮3个HTTP测试和jar冒烟PASS；Wrapper已在A0-S04落地，CI/Compose尚未实现。构建输出位于target且已忽略。

所有演示和评测使用合成数据；业务范围与非目标以交付书为准。

A0-S04：官方Wrapper3.3.4固定Maven3.9.9；父pom的validate要求JDK21及Maven[3.9.9,4.0)，JDK23根/子模块拒绝均实测。首次运行需要网络及用户缓存写权限；不自动安装Java。Unix脚本可用sh ./backend/mvnw调用，但Linux尚未验证。详见[构建工具链验证](docs/验证记录/A0-S04-构建工具链.md)。

2026-12-09：现有B domain与C独立校验已汇总接入，PG Compose/迁移基础已验证；此前尚无数据库描述以此为准。启动/凭据/真实集成命令见[deploy说明](deploy/README.md)，设计见[数据库基础](docs/项目设计/数据库与迁移基础.md)。本轮公共14项单测+2项PG集成测试、C18项结构校验通过，无业务预约接口。

A1-S01已实现受控机构开通及可信身份访问，操作见backend/README.md，业务教程见docs/项目学习/机构与用户管理/结合篇-身份管理完整业务流程.md。identity profile显式启用业务；默认仍为健康骨架。未实现完整机构管理/预约。

机构名称编辑已提供：PATCH自己的/api/tenants/{id}，请求name/expectedVersion，陈旧版本409；详情见backend/README.md及现有机构管理教程。科室名称编辑：PATCH /api/tenants/{tenantId}/departments/{id}，请求name/expectedVersion，旧版本409，code/归属不变，证据见docs/验证记录/科室名称编辑验证.md。检查室基础：POST/GET /api/tenants/{tenantId}/departments/{departmentId}/rooms，房间归属本租户科室，证据见docs/验证记录/检查室基础验证.md；不含设备兼容/排班/可用性。

RabbitMQ本地联调环境已完成真实AMQP认证、发布确认、消费回环及重启持久性验证，操作与镜像摘要见[部署说明](deploy/README.md)，证据见[验证记录](docs/验证记录/RabbitMQ公共接入验证.md)。C1-S03的发布故障测试仍待C执行，不把环境通过当作C4/F15完成。

C1-S03可靠发布局部已由C完成真实MQ测试与教材，详见[验证](docs/验证记录/C1-S03-发布确认与失败重发.md)；不是完整F15/Inbox/Job交付。

设备资料编辑已实现：名称与分类由expectedVersion共同保护，陈旧409，code/科室不变；入口见backend/README，真实PG证据见docs/验证记录/设备名称与分类编辑验证.md。

检查室名称版本编辑已提供（A1-S08/V12）；成功递增version，陈旧409，code/科室不变。默认全量构建本轮已恢复通过，MQ测试默认跳过，详见检查室名称编辑验证记录。

### 模块2配置底座（2026-12-13）

已实现稳定容量单元、简化消耗资源及项目用量、业务日普通/预留配额定义，以及预约日期/提前期、取消改约、候补规则显式配置；规则格式2冻结配置并提供同源事务输入校验门。[D17验证与边界](docs/验证记录/D-M02-17-模块2配置收尾与交易交接.md)保留宽回归文档失败及修复专项，去重120IT无未解决项，13单测另记。容量/配额/initialQuantity不表示可用余额或资源空闲；正式占用、库存/配额扣减释放转换、履约usage及预约确认仍待权威业务接入。前后端接口采用springdoc/OpenAPI，不再由B手写联调清单；模块2完整教材和跨模块验收未完成。
