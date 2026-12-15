> 2026-12-12：本页转为历史参考，不再维护为最新联调依据。负责人已指定springdoc生成OpenAPI/Swagger UI为接口联调入口，实际可用性由A/D验收。

# 机构身份与科室HTTP接口

版本：M01-HTTP-0.1，2026-12-11；状态：**可联调（实现/既有真实HTTP证据已核对，C浏览器联调NOT RUN）**。文档维护B，后端A，接收C。版本指本文档，不表示URL有`/v1`。只包含本页10条路由，不包含工作人员、设备/检查室、内部消息或匿名注册。

## 装配与认证

基础地址默认`http://127.0.0.1:8080`，启用`identity` profile才开放业务。JSON请求使用`Content-Type: application/json`，成功对象字段采用下表camelCase；不套统一data包装。除登录外均须`Authorization: Bearer <本次登录token>`。token为64位小写十六进制，不是JWT；不使用Cookie。登录时不要附带旧Authorization：过滤器也会验证登录请求所携带的头，旧头可能使登录直接401。

租户权威来源是令牌查库得到的Actor.tenantId；URL中的tenantId只是待访问对象，不授予权限。`X-Tenant-Id`、正文填入身份字段均不能切换租户。当前仅有初始ADMIN；写事务内再次核对active、ADMIN、会话撤销/过期。不能用此文档假定完整RBAC已经实现。

## 路由与输入

所有路径ID均为UUID字符串；以下T为`/api/tenants/{tenantId}`，D为`T/departments`。表中“必填”指业务必需；不满足会拒绝，不表示已有Bean Validation注解。字符串不自动trim，长度按Java String.length；名称仅排除空/全空白，前后空格会保留。

|method/path|输入及校验|成功|
|---|---|---|
|POST `/api/auth/login`|JSON tenantKey:string必填、非空白、≤64；username:string必填、非空白、≤64；password:string必填、至少12个Java字符、UTF-8≤72字节|200 Login|
|POST `/api/auth/logout`|无正文；必需有效Bearer头|204，无正文|
|GET `/api/tenants/me`|无正文；从Actor定位机构|200 Tenant|
|GET `T`|路径tenantId必须等于Actor租户|200 Tenant|
|PATCH `T`|JSON name:string必填、非空白、≤120；expectedVersion:Long整数必填、≥1|200 Tenant，新version|
|POST `D`|JSON code:string必填，正则`[a-z][a-z0-9-]{1,31}`（2–32字符）；name同上|201 Department，Location指向详情|
|GET `D`|query limit:int默认50，1..100；offset:int默认0，0..10000|200 DepartmentPage|
|GET `D/{id}`|科室id必须属于当前租户|200 Department|
|GET `D/by-code/{code}`|code同创建校验；当前租户内定位|200 Department|
|PATCH `D/{id}`|JSON name与expectedVersion同机构PATCH；只改名称，不改code/归属|200 Department，新version|

上表实际共10条method/path（机构me与按ID分别计）。未发布DELETE、机构列表、启停、改密码、refresh、患者/工作人员账号或角色分配接口。机构创建是受控CLI，不是浏览器注册。

## 成功对象

|对象|完整字段/类型|
|---|---|
|Login|token:string；expiresInSeconds:long，当前3600|
|Tenant|id:UUID字符串；key:string；name:string；version:long|
|Department|id:UUID字符串；tenantId:UUID字符串；code:string；name:string；version:long|
|DepartmentPage|items:Department[]；limit:int；offset:int；hasMore:boolean|

上述成功字段均非null。long在JSON中为数字；JavaScript不要对超出安全整数的版本做浮点运算，当前未提供字符串版本协议。科室按code升序；服务端多取一条判hasMore，不返回total。下一页可用offset+limit；并发新增时分页不是一致快照，不能据列表证明全范围完整性。

## 错误、重试和时间

|状态|实际情形/前端处理|
|---|---|
|400|Service IllegalArgumentException返回空正文；非法长度、缺版本、非正版本、code格式或分页越界。畸形JSON/类型转换等由框架处理，也不能依赖统一错误体|
|401|无/无效/撤销/过期Bearer，或登录凭据不匹配；清理失效会话并重新登录。合法格式但不存在账号同样拒绝|
|403|跨租户选择、写事务权限失效；不切换租户或降权重试|
|404|当前租户科室id/code不存在；PATCH不存在科室也404|
|409|科室租户内code重复或PATCH旧版本；不自动读取新版本覆盖提交|
|5xx/连接中断|结果未知，先回查，不伪造成功或无限重试|

Controller显式Denied/NotFound/Conflict/IllegalArgumentException处理器返回空正文；登录401为ResponseStatusException，过滤器401/403为sendError，框架可能返回默认错误JSON。**未提供稳定错误码/message Schema**，C先按HTTP状态处理并容忍空正文；不要把所有401正文当同一种形状。非法UUID/正文解析具体错误字段不作契约承诺。

没有Idempotency-Key或业务回执。登录重复会创建新会话；退出后相同token再请求被过滤为401，不能要求重复204。创建科室重复返回409，不是重放201；超时后按code回查，核对内容再决定。PATCH每次成功version+1，即使名称相同；同旧expectedVersion重复为409。未知PATCH结果查询当前名称/版本只能获当前事实，不能证明历史请求归属。

会话期限以数据库clock_timestamp为准，严格expires_at>当前时间才有效。3600是秒数，不是绝对到期时间；无刷新接口，无日期时间请求参数。退出阻止后续请求，不保证取消已经执行中的请求。前端倒计时不是权威授权判断。

## 合成流程示例

仅示意形状，不含可用凭证；实际密码由本机操作者输入，不保存进源码/日志。机构demo-center已通过受控CLI开通为前提。

```json
{"tenantKey":"demo-center","username":"admin","password":"<操作者输入的本机合成密码>"}
```

登录200形状为`{"token":"<服务端返回值>","expiresInSeconds":3600}`。带该token GET `/api/tenants/me`，例如返回：

```json
{"id":"11111111-1111-4111-8111-111111111111","key":"demo-center","name":"合成检查中心","version":1}
```

下列UUID仅为示意，真实请求须用me返回值。POST `/api/tenants/11111111-1111-4111-8111-111111111111/departments`：

```json
{"code":"imaging","name":"合成影像科"}
```

201正文示意：

```json
{"id":"22222222-2222-4222-8222-222222222222","tenantId":"11111111-1111-4111-8111-111111111111","code":"imaging","name":"合成影像科","version":1}
```

列表形状为`{"items":[],"limit":50,"offset":0,"hasMore":false}`（示意空页）。PATCH机构或科室示例`{"name":"合成新名称","expectedVersion":1}`，成功对象version=2；再次同版本提交409，无稳定JSON错误示例。最后POST logout返回204后清理token。

## 启动与证据边界

仓库根、已配置Java21和项目PG，先按[后端说明](../../backend/README.md)受控开通合成机构，勿重置已有密码：

```powershell
. ./scripts/Use-LocalPostgres.ps1
./backend/mvnw.cmd -B -ntp -f backend/pom.xml -pl medslot-server -am package -DskipTests
java -jar backend/medslot-server/target/medslot-server-0.0.1-SNAPSHOT.jar --spring.profiles.active=identity
```

上面为依据构建结构给出的运行入口，本轮B未重启服务/未运行新业务测试。A既有真实验证命令、退出码与边界分别见[身份](../验证记录/机构身份与租户边界.md)、[机构编辑](../验证记录/机构名称编辑验证.md)、[科室](../验证记录/科室创建与查询验证.md)、[科室编辑](../验证记录/科室名称编辑验证.md)。历史全reactor命令不代表当前新增solver已通过；不要直接照抄全量命令掩盖原生失败。实现依据：IdentityController、IdentityConfiguration、IdentityService，以及V3/V4/V5/V7；不是根据旧教程推断。

C须用开发服务器同源代理把`/api`转发到后端（或同源部署）；后端当前未配置跨域CORS。不同端口直接浏览器调用不保证可用，HTTP集成测试PASS不等于浏览器预检通过。代理由C维护，不绕过Bearer。默认健康profile的UP不能证明identity接口启用。

交接：C领取本文件M01-HTTP-0.1，可先接登录→me→机构/科室列表编辑→退出；A待复核本文与最终实现差异，C需反馈实际联调证据。本轮尚未获得A新切片交接或C联调结果；工作人员在研路由不在本版范围。
