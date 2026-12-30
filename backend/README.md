# 后端公共构建与接入约定

学习资料（2026-12-17）：从[十一模块教学导航](../docs/项目学习/文档导航.md)进入，模块1～4教材已齐；篇数不代表业务全验收。下文较早批次的能力限制按当时记录理解，当前事实以任务/证据与正式教材注明日期为准。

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
# 当 medslot-domain 有新改动或本地 .m2 仓库快照过期时，先执行：
./backend/mvnw.cmd -B -ntp -f backend/pom.xml -pl medslot-infrastructure -am -DskipTests install
./backend/mvnw.cmd -f backend/pom.xml -pl medslot-infrastructure compile exec:java '-Dexec.mainClass=com.medslot.infrastructure.identity.InitializeTenant'
./backend/mvnw.cmd -f backend/pom.xml -Ppostgres-it verify
java -jar backend/medslot-server/target/medslot-server-0.0.1-SNAPSHOT.jar --spring.profiles.active=identity
```

首次开通同事务创建机构与初始ADMIN；相同输入重复返回原ID，不同输入冲突退出1，不重置密码。identity profile缺PG配置时启动失败；默认健康骨架不开放/api业务。POST /api/auth/login JSON为tenantKey/username/password，得到token后用Authorization: Bearer令牌访问GET /api/tenants/me；GET /api/tenants/{uuid}只能查自己；POST /api/auth/logout后旧令牌失效。会话1小时，不使用Cookie或客户端身份头。同一tenantKey+username 15分钟内连续失败5次封禁15分钟，期间登录429并带Retry-After；成功登录清空失败计数；错误密码/未知账号/停用状态不区分原因。

本轮已开通合成demo-center/admin，密码保存在忽略的deploy/.secrets/bootstrap_password，只在本机使用；不要再次随机生成并替换该文件来“重置”已初始化机构。测试使用独立identity_UUID schema并清理，不删除demo机构或其他窗口数据。

V3已执行，不得改写。默认迁移入口现在包含db/migration和C的db/outbox，按版本顺序执行；C仍维护Outbox自身实现。详细[机构教程](../docs/项目学习/机构与用户管理/结合篇-身份管理完整业务流程.md)、[设计](../docs/项目设计/机构身份与会话.md)、[证据](../docs/验证记录/机构身份与租户边界.md)。完整RBAC/账户管理/机构启停尚未实现；机构名称编辑见下。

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

## 检查设备基础

identity profile：/api/tenants/{tenantId}/departments/{departmentId}/equipment，POST {"code":"ct-01","name":"合成CT","typeCode":"ct"} 返回201；GET列表（limit默认50，1..100；offset默认0，0..10000）、/{id}、/by-code/{code}。Bearer身份必须属本机构。typeCode仅分类，不提供调度能力。真实测试运行根命令 -Ppostgres-it verify，见docs/验证记录/检查设备基础验证.md。

设备资料编辑：PATCH /api/tenants/{tenantId}/departments/{departmentId}/equipment/{id}，JSON {"name":"合成主机","typeCode":"ct","expectedVersion":1}，成功200带新version，陈旧409，未知404，非法400。code及科室归属不变。V11升级旧设备为version1。冲突先GET核对，不自动覆盖。

检查室名称编辑：PATCH /api/tenants/{tenantId}/departments/{departmentId}/rooms/{id}，JSON {"name":"合成影像一室","expectedVersion":1}。创建/查询均带version，成功200版本加1，旧版本409；不改code或归属。V12升级旧行version1。根目录加载PG环境并运行-Ppostgres-it verify。

## 开发Swagger与自动OpenAPI

仅显式开启identity,dev-openapi且无prod时可读文档；默认关闭，prod即使误设开关也被专用安全链拒绝。Boot3.5.16使用springdoc2.10.1。先Java21、在原仓库根加载PG环境：

```powershell
. ./scripts/Use-LocalPostgres.ps1
./backend/mvnw.cmd -B -ntp -f backend/pom.xml -pl medslot-server -am -DskipTests package
java -jar backend/medslot-server/target/medslot-server-0.0.1-SNAPSHOT.jar --spring.profiles.active=identity,dev-openapi
```

浏览器http://127.0.0.1:8080/swagger-ui.html，机器JSON http://127.0.0.1:8080/v3/api-docs。Authorize输入登录返回的原始token（UI自动加Bearer）；仅查看文档无需登录，执行业务仍需合法角色。不要把真实账号/令牌贴到源码、截图或文档，UI不持久保存授权。新增源码需构建并重启当前服务才反映在线定义。

在线不可达时C读取contracts/http/接口定义.json。每次-Ppostgres-it verify中的OpenApiIT自动更新该文件；隔离/CI可用MEDSLOT_OPENAPI_OUTPUT绝对路径指向共享仓库。已运行开发服务时也可由Agent执行脚本自动拉取，无需负责人手动导出：

```powershell
./scripts/Export-OpenApi.ps1
# 可选：-BaseUri http://127.0.0.1:8080 -OutputPath contracts/http/接口定义.json
```

OpenAPI含当前全部已实现/api映射和字段/鉴权/错误补充；不是所有业务已验收承诺。B继续发布版本/冲突、未知结果、到期与SSE语义及联调状态，C读取在线或文件后结合B说明。验收入口：-Ppostgres-it '-Dit.test=OpenApiIT,ProductionDocsIT' '-Dfailsafe.failIfNoSpecifiedTests=false' verify（选server及其依赖，避免solver原生阻塞）。源代码默认仍只有健康profile，不开DB业务或文档。

账号启停：GET/PATCH /api/tenants/{tenantId}/accounts/{id}，JSON {"active":false,"expectedVersion":1}。成功200版本推进且全部目标会话撤销；启用不复活旧token，最后有效ADMIN停用409。与人员资源运营状态无关。V23升级会撤销旧会话，原账号须重登。

账号角色：PUT /api/tenants/{tenantId}/accounts/{id}/roles，JSON {"roles":["ADMIN","EXAM_STAFF"],"expectedVersion":1}。仅本机构有效ADMIN；roles完整替换、非空去重，当前只允许 ADMIN/EXAM_STAFF，EXAM_STAFF必须绑定工作人员；角色/账号version/全部目标会话同事务，最后有效ADMIN不能被移除，自己变更角色后当前token失效。旧版本409，未知结果先GET账号核对；不自动拿新版本覆盖。完整F01-05/06/07仍未完成。

检查人员只读范围：EXAM_STAFF 可用有效会话 GET /api/tenants/{tenantId}/departments/{departmentId}（仅本科室）和 GET /api/tenants/{tenantId}/departments/{departmentId}/staff/{staffId}（仅自己）。同事、他科室、他租户、staff列表/by-code、患者和D资源接口仍403；ADMIN仍按租户读取。范围来自服务端 /api/auth/me 的 staffId/departmentId，不能由路径或请求体声明。完整F01-06仍未完成。

工作人员启停：ADMIN 用 GET/PATCH /api/tenants/{tenantId}/departments/{departmentId}/staff/{id}/status，PATCH JSON {"active":false,"expectedVersion":1}。停用/启用都推进staff.version并撤销关联账号全部会话，旧token不复活；停用最后有效ADMIN的staff档案409。不删除档案/账号/角色/D资源，不改变principal.active；V17/V23已有staff.version/active，无新迁移。D的staff_resource/资质/排班/分配不随本接口停用。

机构停用/恢复：不提供HTTP自助停用，避免租户管理员自锁。使用本地受控命令`SetTenantActive`，读取MEDSLOT_TENANT_KEY、MEDSLOT_TENANT_ACTIVE(true/false)、MEDSLOT_TENANT_EXPECTED_VERSION及现有MEDSLOT_DB_*，可选MEDSLOT_DB_SCHEMA（默认medslot）。按tenant_key+version更新active并撤销该租户全部会话；停用/恢复都撤会话，不删除机构/用户/科室/资源/业务历史。命令失败退出1且不打印连接串/凭据。ADR-012仍PROPOSED，HTTP平台运营入口未实现；停用后未结束预约/任务处置待后续模块。

认证清理：本地命令`CleanupAuthSessions`读取MEDSLOT_DB_*、可选MEDSLOT_DB_SCHEMA（默认medslot）与MEDSLOT_SESSION_RETENTION_DAYS（默认7），单事务删除过期会话、超过保留期的已撤销会话和1天前且未封禁的login_throttle行；无自动调度器，需宿主定时任务调用。命令失败退出1且不打印连接串/密码/token。

患者账号：ADMIN 用 POST /api/tenants/{tenantId}/patients/{patientId}/account，JSON {"username":"patient-login","password":"Synthetic-password-91"} 创建，固定PATIENT角色；GET同路径查询。一患者至多一个账号，用户名机构内唯一，不能兼staff，不能通过角色管理提升。患者用现有登录；GET /api/auth/me 返回patientId；PATIENT只能GET /api/tenants/{tenantId}/patients/me 和本人 /patients/{id}，列表/by-code/改患者/账号管理均403；ADMIN仍按租户读取。V29已占用，D后续迁移从V30起。未实现患者自助注册/找回密码/改资料/预约对象访问。

患者修改密码：PATIENT 用 PUT /api/tenants/{tenantId}/patients/me/password，JSON {"currentPassword":"...","newPassword":"..."}；必须当前密码正确、新旧不同，成功204并撤销本人全部会话，旧token/旧密码失效。连续5次当前密码错误后第6次429+Retry-After（阈值复用登录配置）；成功改密或ADMIN重设清除该计数，登录限流与改密限流独立。无免当前密码找回、邮件或管理员代改；未做独立IP/多实例限流/审计。

认证配置与自动清理：identity profile 读取 `MEDSLOT_LOGIN_MAX_FAILURES`（默认5，1..100）、`MEDSLOT_LOGIN_WINDOW_SECONDS`（默认900，1..86400）、`MEDSLOT_LOGIN_BLOCK_SECONDS`（默认900）、`MEDSLOT_SESSION_RETENTION_DAYS`（默认7，1..3650）、`MEDSLOT_AUTH_CLEANUP_ENABLED`（默认true）、`MEDSLOT_AUTH_CLEANUP_INITIAL_DELAY_MS`（默认300000）、`MEDSLOT_AUTH_CLEANUP_FIXED_DELAY_MS`（默认3600000）。`AuthMaintenance` 单实例定时清理过期/旧撤销会话和陈旧throttle；失败只记录异常类名并继续。没有多实例Lease/Fencing/Job/死信，不能把Spring调度当完整C4 Job Engine。清理命令`CleanupAuthSessions`仍保留用于人工维护。

认证审计：ADMIN 用 GET /api/tenants/{tenantId}/auth-events?limit=50&offset=0 查询本租户认证安全事件，按 created_at 倒序、无 total；事件含登录成功/失败、患者改密、账号启停、角色变更、患者/工作人员账号创建、密码重设、机构启停，不含密码/hash/token/请求体。成功事件与业务同事务，登录/改密失败为best-effort。V32由A占用，D后续从V33起；无不可篡改/保留/导出/告警/SIEM。

### 本机构账号目录与安全退出（A-M01-21）

identity环境下，ADMIN可用GET `/api/tenants/{tenantId}/accounts?limit=50&offset=0`分页查初始管理员、工作人员和患者账号。返回安全账号字段及roles/active/version、可空staffId/patientId，不返回密码hash或token；limit1..100、offset0..10000，hasMore不等于total，多页不是一致快照。业务说明以运行服务生成的OpenAPI为准。

患者自助改密在正式事务内重新锁定并校验租户/账号/会话，避免计算hash期间撤销仍可提交。POST `/api/auth/logout`成功仍204，当前会话撤销与审计同事务；审计失败返回失败且不宣称已退出，旧会话可能仍有效。重复使用已撤销token为401，不是幂等回执。机构启停沿用负责人已接受的ADR-012本地命令，不新增ADMIN自停用HTTP入口。
