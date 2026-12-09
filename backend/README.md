# 后端公共构建与接入约定

当前：A0-S03 Server与A0-S04公共构建入口；Java21、Wrapper固定Maven3.9.9、Spring Boot3.5.16。所有命令从仓库根执行，先确保Wrapper --version中的Java为21。本机JDK21路径为C:/Program Files/Java/jdk-21，构建进程显式核对JAVA_HOME/Java版本。根构建由A维护，不新增第二套聚合工程。

```powershell
./backend/mvnw.cmd -B -ntp -f backend/pom.xml verify
./backend/mvnw.cmd -B -ntp -f backend/pom.xml -pl medslot-server test
java -jar backend/medslot-server/target/medslot-server-0.0.1-SNAPSHOT.jar
```

默认监听127.0.0.1:8080，GET /actuator/health、/actuator/health/liveness、/actuator/health/readiness返回UP。SERVER_ADDRESS/SERVER_PORT或命令行可覆盖；没有业务认证/数据库/MQ。当前UP只说明本Server健康。手动Ctrl+C停止；自动独立启动检查用 `./scripts/Test-ServerSmoke.ps1`（随机端口、自动清理自身进程）。

| 维护者 | 目录/包与测试入口 |
|---|---|
| A | backend/pom.xml统一版本/模块；medslot-server/src/main/java/com/medslot/server，测试src/test/java/com/medslot/server |
| B | 实际算法应落backend/medslot-domain/src/main/java/com/medslot/项目设计/availability，JUnit同模块src/test/java/com/medslot/项目设计/availability；无Spring/SQL/OR-Tools依赖 |
| C | 草案Schema在docs/接口契约；若Python校验，自己提供独立实际测试命令；若Java实现，先向A说明模块/依赖，由A接入，不塞进Server或另建根pom |

目前domain已有B真实源码，但尚未注册Maven模块，A0-S05负责接入，不创建空模块或把未注册命令称已可执行。B文件就绪后A创建纯Java子pom（父com.medslot:medslot-backend:0.0.1-SNAPSHOT，仅测试依赖JUnit/AssertJ等），注册到backend/pom.xml，再实际验证 `./backend/mvnw.cmd -B -ntp -f backend/pom.xml -pl medslot-domain test`。C如果选择Python，不依赖这个Java模块，但不得把结构校验算Java同事务通过。

暂未创建application/infrastructure/worker/bench空模块；未来按实际职责加入，domain不依赖Spring，server与worker不互相编译依赖。共享pom由A单写，B/C只交必要接入增量和自己的代码/测试。测试报告与构建输出在各模块target/（已忽略）；不得提交缓存或秘密文件。

[技术验证记录](../docs/验证记录/A0-S03-服务启动验证.md) / [真实验证](../docs/验证记录/A0-S03-服务启动验证.md)。A0-S04已补官方Wrapper与validate工具链规则；CI/容器与性能仍未验证。


A0-S04：官方Wrapper3.3.4固定Maven3.9.9；父pom的validate要求JDK21及Maven[3.9.9,4.0)，JDK23根/子模块拒绝均实测。首次运行需要网络及用户缓存写权限；不自动安装Java。Unix脚本可用sh ./backend/mvnw调用，但Linux尚未验证。详见[构建工具链验证](../docs/验证记录/A0-S04-构建工具链.md)。

公共接入已完成：domain源码/JUnit已注册，命令 ./backend/mvnw.cmd -f backend/pom.xml -pl medslot-domain test；整体verify含11项domain和3项Server。C保持独立 python -B -m unittest discover -s contracts/k4/tests -v，本轮18项通过，非同事务或MQ验证。旧未接入文字以此为准。


数据库基础：medslot-infrastructure已注册，JDBC42.7.11/Flyway11.7.2/Spring JDBC与事务6.2.19。正常verify默认不连PG；真实集成需先 `. ./scripts/Use-LocalPostgres.ps1` 再 `./backend/mvnw.cmd -f backend/pom.xml -Ppostgres-it verify`。初始化、迁移CLI与C同事务接入见[deploy说明](../deploy/README.md)，V1已执行不得改写，V2由C1-S02实现。旧domain尚未接入文字为历史，当前模块已真实存在。

## 机构开通与可信访问

决策011已批准受控本地开通，不提供匿名注册。先加载PG环境，按本地配置设置MEDSLOT_TENANT_KEY、MEDSLOT_TENANT_NAME、MEDSLOT_ADMIN_USERNAME、MEDSLOT_ADMIN_PASSWORD。密码至少12字符且UTF-8不超过72字节，不放命令参数或Git。执行：

```powershell
. ./scripts/Use-LocalPostgres.ps1
./backend/mvnw.cmd -f backend/pom.xml -pl medslot-infrastructure compile exec:java '-Dexec.mainClass=com.medslot.infrastructure.identity.InitializeTenant'
./backend/mvnw.cmd -f backend/pom.xml -Ppostgres-it verify
java -jar backend/medslot-server/target/medslot-server-0.0.1-SNAPSHOT.jar --spring.profiles.active=identity
```

首次开通同事务创建机构与初始ADMIN；相同输入重复返回原ID，不同输入冲突退出1，不重置密码。identity profile缺PG配置时启动失败；默认健康骨架不开放/api业务。POST /api/auth/login JSON为tenantKey/username/password，得到token后用Authorization: Bearer令牌访问GET /api/tenants/me；GET /api/tenants/{uuid}只能查自己；POST /api/auth/logout后旧令牌失效。会话1小时，不使用Cookie或客户端身份头。

本轮已开通合成demo-center/admin，密码保存在忽略的deploy/.secrets/bootstrap_password，只在本机使用；不要再次随机生成并替换该文件来“重置”已初始化机构。测试使用独立identity_UUID schema并清理，不删除demo机构或其他窗口数据。

V3已执行，不得改写。默认迁移入口现在包含db/migration和C的db/outbox，按版本顺序执行；C仍维护Outbox自身实现。详细[机构教程](../docs/教学文档/机构管理/机构开通与访问.md)、[设计](../docs/项目设计/机构身份与会话.md)、[证据](../docs/验证记录/机构身份与租户边界.md)。完整RBAC/账户管理/机构启停尚未实现；机构名称编辑见下。

名称编辑：identity profile启用时，GET /api/tenants/me返回version。PATCH /api/tenants/{自己的UUID}，JSON {"name":"新的合成机构名","expectedVersion":1}，带Bearer令牌；成功200并递增版本，旧版本409。缺版本/非正版本/空名称/超过120字符400，跨租户403，无认证401。不要在409后自动换成最新版本重试。V4是新增迁移，既有V3不变，启动identity或运行迁移命令即可应用；数据库与HTTP测试仍用-Ppostgres-it verify。

## 科室创建、查询与名称编辑

identity profile下，带已有Bearer会话访问 /api/tenants/{自己的机构UUID}/departments。
POST JSON：{"code":"imaging","name":"影像科"}，成功201、重复409；响应含version=1。
GET该路径返回items/limit/offset/hasMore；limit默认50且1..100，offset默认0且0..10000。
GET /departments/{科室UUID} 或 /departments/by-code/imaging 查询本机构详情（含version）。
PATCH /departments/{科室UUID}，JSON {"name":"医学影像科","expectedVersion":1}；成功200并递增version，旧版本409，code/tenant_id不变，不推进tenant.version。缺版本/非正版本/空名称/超过120字符400，未认证401，跨机构403，无记录404。409后先GET核对，不自动拿最新版本覆盖。
非法参数400、未认证401、跨机构403、无记录404。响应未知先按code查询核对，不自动覆盖。V7为department增加version，既有V5不改。

检查室基础：嵌套路径`/api/tenants/{tenantId}/departments/{departmentId}/rooms`，POST JSON `{"code":"ct-room","name":"CT Room"}` 成功201，重复code 409；GET列表支持limit/offset，GET `/{roomId}`、`/by-code/{code}`。房间必须属于本租户科室；跨租户403、未知/他人id 404、未认证401、非法400。V8新增exam_room，含复合外键与租户内唯一code；尚不包含检查室编辑/启停、支持项目、设备兼容或排班。
真实PG回归命令：在仓库根加载scripts/Use-LocalPostgres.ps1后执行 ./backend/mvnw.cmd -B -ntp -f backend/pom.xml -Ppostgres-it verify（需Java21）。
