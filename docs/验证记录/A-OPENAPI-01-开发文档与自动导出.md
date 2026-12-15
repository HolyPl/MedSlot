# 开发Swagger、OpenAPI与自动导出

2026-12-12，A-OPENAPI-01。负责人明确授权A统一接入；接管D已移交草稿，未生成第二套。B维护业务语义/接口发布及模块教材，D核对资源Schema，C读取在线JSON或共享文件。springdoc2.10.1依据官方Boot3.5.x兼容表 https://springdoc.org/v2/ ，不是Boot4的3.x。

## 实际配置与边界

server/pom采用springdoc-openapi-starter-webmvc-ui2.10.1。application.yml默认api-docs/UI关闭；application-dev-openapi.yml仅dev-openapi且非prod开启，ApiDocumentation同样要求identity & dev-openapi & !prod。旧application-dev.yml不再隐式开启。

DevelopmentDocsSecurity为最高优先级专用链，只匹配/v3/api-docs/**、/v3/api-docs.yaml、/swagger-ui/**、/swagger-ui.html。只有identity+dev-openapi且非prod允许匿名读文档；其他环境denyAll，即使误开启springdoc属性也拒绝。业务路径继续既有Bearer/ADMIN链，绝不permitAll全站。UI不持久保存授权，不增加CORS、公开注册或运行权限。仅合成数据，本机默认绑定不变。

## 生成内容与单一来源

自动扫描当前所有/api路由/请求/响应；OpenApiIT对照Spring实际映射逐path/method断言，避免旧接口漏项。Bearer scheme、登录匿名与me/logout认证语义、ADMIN说明，201/200/204及400/401/403/404/409/500适用错误，DTO必填/范围/示例、密码writeOnly、版本、分页、ID与资源身份区别均在ApiDocumentation补充。D JsonNode请求的能力/兼容/支持项目/时长/人员资源/资质/资源需求补显式schema，不能只留下通用JsonNode。

不把自动文档等同业务验收：B仍要核对幂等边界、409/expectedVersion、到期/权限、特殊集合规则及未来SSE；新增D业务出现在文档也不证明其功能测试已通过。响应没有真实令牌/密码或内部sessionHash，servers使用相对/避免随机测试端口污染离线定义。

在线：http://127.0.0.1:8080/swagger-ui.html 和 /v3/api-docs。离线：contracts/http/接口定义.json。OpenApiIT在每次PG集成verify自动写离线文件，默认以server模块../../contracts定位；隔离/CI可用MEDSLOT_OPENAPI_OUTPUT指定共享绝对路径。scripts/Export-OpenApi.ps1可从已启动开发服务自动拉取并验证JSON，无需手工复制/导出，失败不会伪造成功。用法见backend/README.md。

## 实际测试与局限

openapi-final.log：新隔离副本完整相关verify 2026-12-12 14:36:09 BUILD SUCCESS/退出0，infra26 PG及server50集成测试共76通过，健康单测4通过，MQ26默认跳过，不含solver/domain。覆盖账号23项身份测试、D当时已实现资源、OpenApiIT与ProductionDocsIT。该轮后补了字段描述/导出脚本测试与更强非dev拒绝，不能冒充全部修订已在这一轮运行。

openapi-export.log 14:37:28退出0：最终字段元数据、在线脚本拉取实际运行，导出JSON路径数一致；openapi-guard.log 14:38:53退出0：独立安全链加强后，生产即使强制springdoc开关为true仍403，开发UI/JSON/业务401不变。两轮为专项，不与完整回归相加。

随后纳入D新resource-requirements路由，最新专项openapi-current.log结果下补。每轮使用新/已通过的隔离产品快照，不删共享target；测试随机schema并仅清理自身资源。OpenApiIT运行真实HTTP服务、读取Swagger UI HTML和JSON、遍历路由、验证Schema/版本/成功状态/无敏感内部字段，并启动真实PowerShell导出脚本；未做浏览器像素/人工点击视觉验收。

默认及prod关闭测试、文档链隔离与业务401是已实现保护，不是对公网生产部署的认证。没有用Swagger绕过任何后端授权，不把MQ跳过算PASS。原始target日志会被后续构建覆盖，不提交其缓存或凭据。

## 最终收尾结果

openapi-current.log 14:40:05专项退出0，纳入D resource-requirements后覆盖32路径/55操作。Review发现Windows PowerShell自动解码中文可能失真及OpenAPI3.1不保留本项目nullable标记，已修正脚本按UTF-8原始响应无损写入，并显式生成OpenAPI3.0。

最终openapi-utf8.log 2026-12-12 14:43:11 BUILD SUCCESS/真实退出0：OpenApiIT与ProductionDocsIT两项集成通过，健康默认文档关闭等4项单测通过。测试使用实际运行服务启动PowerShell Export脚本，断言导出JsonNode与在线JsonNode完全一致，明确检查中文及Self.staffId.nullable；最终文件openapi=3.0.1、32路径/55操作。生产测试强制开启springdoc属性仍403，匿名业务401，dev UI/JSON200；不等同浏览器像素测试或真实业务调用全覆盖。

D新资源需求Schema已纳入；新增路由源码出现不自动证明功能验收，B仍核对版本/状态与复杂规则。开发文档profile为identity,dev-openapi，包含prod时拒绝；默认dev单独不开放。没有改业务认证、没有凭据/缓存/构建产物入库，无提交推送。

2026-12-12 D核对收口：依据服务staff.size()>2与未配置返回null，修正需求staff.maxItems=2、roomQuantity.nullable=true、configured=false说明；version说明改为exam_item目录/时长/需求共用、staff_resource类别/资质共用，不再泛称独立。资质Replace组件两集合必填，内联契约不变。新增字段断言，openapi-review.log14:46:24 BUILD SUCCESS/退出0（文档2IT+健康4），真实导出已更新，仍32路径55操作；没有改业务源码或开启新功能。

2026-12-12 A-M01-09收口：新增账号角色路由后，真实导出为35路径/59操作，`RoleSet` schema含roles 1..2、uniqueItems、ADMIN/EXAM_STAFF枚举及必填；上段32/55是A-OPENAPI-01当时快照。详见[账号角色验证](A-M01-09-账号角色集合管理与降权会话撤销.md)。

2026-12-12 A-M01-11收口：新增工作人员启停状态GET/PATCH后，真实导出为36路径/61操作；`StaffStatusUpdate` required含active/expectedVersion，`StaffStatus.active`/`version`描述为工作人员语义。详见[工作人员启停验证](A-M01-11-工作人员启停与会话撤销.md)。

2026-12-12 A-M01-13收口：登录限流不新增路径，仍36路径/61操作；登录操作新增429及Retry-After说明，OpenApiIT已断言。详见[登录限流验证](A-M01-13-登录限流与会话清理.md)。

2026-12-12 A-M01-14收口：新增患者账号GET/POST与`/patients/me`后，真实导出为38路径/64操作；`Self.patientId` nullable，`NewPatientAccount` required username/password，患者GET描述含PATIENT范围。详见[患者账号验证](A-M01-14-患者账号与本人访问.md)。

2026-12-12 A-M01-15收口：新增`PUT /patients/me/password`后，真实导出为39路径/65操作；`PatientPasswordChange` required currentPassword/newPassword、两字段writeOnly，成功204。详见[患者自助改密码验证](A-M01-15-患者自助修改密码.md)。

2026-12-12 A-M01-17收口：不新增路径，仍39路径/65操作；患者改密操作新增429（PATIENT_PASSWORD封禁）描述，OpenApiIT已断言。详见[患者改密失败限流](A-M01-17-患者改密失败限流.md)。

2026-12-12 A-M01-18收口：新增`GET /tenants/{tenantId}/auth-events`后，真实导出为40路径/66操作；`AuthEvent`/`AuthEventPage` schema 不含password/token。详见[认证安全事件审计](A-M01-18-认证安全事件审计.md)。
