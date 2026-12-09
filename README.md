# MedSlot

医疗检查多资源协同预约与动态履约平台，以 Java 权威业务服务为主，单领域 Agent 为辅。围绕多资源原子预约、时间索引、组合调度与最小扰动恢复、可靠工作流、求解器增强型 Agent 五个核心主题，交付同一个完整产品。

## 当前状态

2026-12-08：处于 M0 规格审查与工程规划阶段，已形成后端开发手册及三个执行 Agent 的分工。本地 main 已接入远端已有文档历史，工作区保留未提交增量；A0-S03 已交付 Java21/Maven/Spring Boot 最小Server、HTTP健康测试与独立jar冒烟。尚无预约业务、数据库迁移或容器配置，M0/G0仍未完整验收。

当前先完成全部后端，不安排前端开发；通过 REST/SSE、脚本和权威数据库终态验证业务闭环，前端后续安排。Java、Redis、WSL、Docker 已由负责人说明存在，优先使用 Docker 隔离依赖；环境按当前功能按需使用；本轮已验证JDK21.0.7/Maven3.9.9，其他组件沿用启动交接中的事实，不做全环境预检。数据库和模型凭证不写入仓库。

指定远端：[HolyPl/MedSlot](https://github.com/HolyPl/MedSlot)。2026-12-08 安装并授权 ChatGPT Codex Connector 后，已确认私有仓库、默认分支 main、读写权限及上传前空分支列表。本次按负责人授权通过连接器上传项目文档；A0-S02 已接入真实 main 历史并保留本地增量，详见[保护与对齐记录](docs/研发日志.md)；没有提交或推送新版本。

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

A1-S01已实现受控机构开通及可信身份访问，操作见backend/README.md，业务教程见docs/教学文档/机构管理/机构开通与访问.md。identity profile显式启用业务；默认仍为健康骨架。未实现完整机构管理/预约。

机构名称编辑已提供：PATCH自己的/api/tenants/{id}，请求name/expectedVersion，陈旧版本409；详情见backend/README.md及现有机构管理教程。科室名称编辑：PATCH /api/tenants/{tenantId}/departments/{id}，请求name/expectedVersion，旧版本409，code/归属不变，证据见docs/验证记录/科室名称编辑验证.md。检查室基础：POST/GET /api/tenants/{tenantId}/departments/{departmentId}/rooms，房间归属本租户科室，证据见docs/验证记录/检查室基础验证.md；不含设备兼容/排班/可用性。

RabbitMQ本地联调环境已完成真实AMQP认证、发布确认、消费回环及重启持久性验证，操作与镜像摘要见[部署说明](deploy/README.md)，证据见[验证记录](docs/验证记录/RabbitMQ公共接入验证.md)。C1-S03的发布故障测试仍待C执行，不把环境通过当作C4/F15完成。
