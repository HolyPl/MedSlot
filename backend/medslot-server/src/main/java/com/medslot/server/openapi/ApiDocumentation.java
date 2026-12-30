package com.medslot.server.openapi;

import io.swagger.v3.oas.models.*;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.*;
import io.swagger.v3.oas.models.parameters.RequestBody;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.security.*;
import java.math.BigDecimal;
import java.util.*;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.*;

@Configuration
@Profile("identity & dev-openapi & !prod")
public class ApiDocumentation {
    @Bean OpenAPI medslotApi() {
        return new OpenAPI().info(new Info().title("MedSlot 已实现接口").version("development")
            .description("仅合成数据。机构取自服务端会话，路径租户不能建立权限。ADMIN管理接口，auth/me与logout允许有效会话。"))
            .servers(List.of(new io.swagger.v3.oas.models.servers.Server().url("/").description("同源地址；离线文件请配置实际开发服务地址")))
            .components(new Components().addSecuritySchemes("bearerAuth",
                new SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("bearer")));
    }

    @Bean OpenApiCustomizer businessContracts() {
        return api -> {
            if(api.getComponents().getSchemas()!=null) api.getComponents().getSchemas().forEach((type,schema)-> {
                // D-owned resource-search and patient-booking schemas keep their own independent OpenAPI semantics.
                if(type.startsWith("ResourceSearch") || type.startsWith("Booking") || type.startsWith("GeneratePlans")
                    || type.startsWith("GenerateChangePlans") || type.startsWith("Change")
                    || type.startsWith("AppliedChange") || type.startsWith("TaskSlot") || type.startsWith("ReleaseSummary")
                    || type.startsWith("ResourceUnitView") || type.startsWith("Waitlist")
                    || type.startsWith("Entry") || type.startsWith("Offer")
                    || type.startsWith("AcceptOffer") || type.startsWith("DeclineOffer") || type.startsWith("WithdrawEntry")
                    || type.startsWith("Plan") || type.startsWith("Hold") || type.startsWith("Confirm")
                    || type.startsWith("Appointment") || type.equals("TaskSummary")
                    || type.startsWith("AgentRo") || type.startsWith("Safe")) return;
                if(schema.getProperties()==null) return;
                schema.getProperties().forEach((field,value)-> {
                    Schema<?> prop=(Schema<?>)value;
                    switch(field.toString()) {
                        case "expectedVersion" -> {prop.setMinimum(BigDecimal.ONE);prop.setDescription("必填：先读取对象版本，陈旧409；不自动拿新版本覆盖。");prop.setExample(1);}
                        case "name" -> {prop.setMinLength(1);prop.setMaxLength(120);prop.setDescription("合成显示姓名/名称，非空白，不自动trim。");prop.setExample("合成示例");}
                        case "username" -> {prop.setMinLength(1);prop.setMaxLength(64);prop.setDescription("机构内唯一登录名，非空白，不自动trim。");}
                        case "password" -> {prop.setMinLength(12);prop.setMaxLength(72);prop.setWriteOnly(true);prop.setFormat("password");prop.setDescription("仅请求；至少12 Java字符且最多72 UTF-8字节；不得记录或回显。");}
                        case "code", "typeCode" -> {prop.setPattern("^[a-z][a-z0-9-]{1,31}$");prop.setMinLength(2);prop.setMaxLength(32);prop.setDescription(field.equals("typeCode")?"设备人工分类，不等于检查能力或替代关系":"机构内业务编码；不以姓名代替唯一身份");prop.setExample("synthetic-01");}
                        case "tenantKey" -> {prop.setMinLength(1);prop.setMaxLength(64);prop.setDescription("机构登录标识；非空白，未知机构与错误凭据统一401。");}
                        case "version" -> {if(type.equals("StaffStatus"))
                            prop.setDescription("工作人员档案版本；停用/启停与姓名/科室资料共用，不等于账号版本或D资源版本。");
                        else prop.setDescription("当前聚合版本：检查项目目录/时长/资源需求共享exam_item版本；人员资源类别/资质共享staff_resource版本；其他对象按各自聚合版本处理。");prop.setMinimum(BigDecimal.ONE);}
                        case "configured" -> prop.setDescription("此子配置是否已显式设置；false表示尚未配置，不是无需资源或显式零值。");
                        case "beforeSeconds", "afterSeconds" -> {prop.setMinimum(BigDecimal.ZERO);prop.setMaximum(BigDecimal.valueOf(Integer.MAX_VALUE));prop.setDescription("非负整数秒，不取默认网格，不代表临床上限。");}
                        case "roomQuantity" -> {if(type.equals("ExamResourceRequirements")){prop.setNullable(true);prop.setDescription("已配置时为房间需求数量；configured=false时为null，不是0。");}}
                        case "active" -> prop.setDescription(type.equals("StaffStatus") || type.equals("StaffStatusUpdate")
                            ? "工作人员存储状态；停用后登录/旧会话拒绝，不删除档案或D资源"
                            : "账号存储状态；启用不复活旧令牌，也不改变人员资源状态。");
                        case "id" -> prop.setDescription("对象不可变UUID；与业务编码区分");
                        case "tenantId" -> prop.setDescription("权威机构UUID，来自服务端身份；路径值不授予权限");
                        case "principalId" -> prop.setDescription("登录账号UUID，不是人员资源ID");
                        case "staffId" -> prop.setDescription("工作人员档案UUID；未绑定的初始ADMIN为null");
                        case "patientId" -> prop.setDescription("患者档案UUID；PATIENT主体必填，工作人员/初始ADMIN为null");
                        case "departmentId" -> prop.setDescription("同租户科室UUID；初始ADMIN自身上下文可为空");
                        case "resourceId" -> prop.setDescription("独立的可调度人员资源UUID，与staffId不同");
                        case "roles" -> prop.setDescription("服务端角色集合，客户端不能声明授权");
                        case "token" -> {prop.setDescription("登录返回的高熵不透明令牌，仅在本机安全保存，不是JWT");prop.setPattern("^[0-9a-f]{64}$");}
                        case "expiresInSeconds" -> prop.setDescription("当前会话有效秒数，数据库时钟决定期限");
                        case "items" -> prop.setDescription("本页对象列表；多次分页不是一致快照");
                        case "hasMore" -> prop.setDescription("取limit+1行判断后续是否还有记录，不表示总数");
                        case "serviceDurationSeconds" -> {prop.setNullable(true);prop.setDescription("预计服务整数秒，未配置为null，不采用临床默认值");}
                        default -> {if(prop.getDescription()==null)prop.setDescription("实际响应/请求字段："+field);}
                    }
                });
                if(Set.of("Credentials","NewStaffAccount","AccountState","ResetPassword","NewPatient","EditPatient","Rename","NewDepartment","RenameDepartment","NewEquipment","EditEquipment","NewStaff","NewRoom","EditRoom","EditStaff","StaffStatusUpdate","NewPatientAccount","PatientPasswordChange").contains(type))
                    schema.setRequired(new ArrayList<>(schema.getProperties().keySet()));
                if(type.equals("Self") || type.equals("StaffAccount") || type.equals("AccountSummary")) {
                    if(schema.getProperties().containsKey("staffId")) ((Schema<?>)schema.getProperties().get("staffId")).setNullable(true);
                    if(schema.getProperties().containsKey("departmentId")) ((Schema<?>)schema.getProperties().get("departmentId")).setNullable(true);
                    if(schema.getProperties().containsKey("patientId")) ((Schema<?>)schema.getProperties().get("patientId")).setNullable(true);
                }
                if(type.equals("Replace") && schema.getProperties().containsKey("examItemIds") && schema.getProperties().containsKey("equipmentIds"))
                    schema.setRequired(List.of("expectedVersion","examItemIds","equipmentIds"));
            });
            api.getPaths().forEach((path,item) -> item.readOperationsMap().forEach((method,op) -> {
            boolean login=path.equals("/api/auth/login");
            boolean self=path.equals("/api/auth/me") || path.equals("/api/auth/logout");
            boolean scopedRead=method==PathItem.HttpMethod.GET && (path.equals("/api/tenants/{tenantId}/departments/{id}")
                || path.equals("/api/tenants/{tenantId}/departments/{departmentId}/staff/{id}"));
            boolean patientMe=method==PathItem.HttpMethod.GET && path.equals("/api/tenants/{tenantId}/patients/me");
            boolean patientRead=method==PathItem.HttpMethod.GET && path.equals("/api/tenants/{tenantId}/patients/{id}");
            boolean patientPassword=method==PathItem.HttpMethod.PUT && path.equals("/api/tenants/{tenantId}/patients/me/password");
            op.setSecurity(login ? List.of() : List.of(new SecurityRequirement().addList("bearerAuth")));
            // D-owned resource-search and D-M04-01/02 patient-booking endpoints keep their own @Operation/@ApiResponses semantics.
            if(path.equals("/api/tenants/{tenantId}/resource-search")
                || path.startsWith("/api/tenants/{tenantId}/operations/")
                || path.equals("/api/tenants/{tenantId}/exam-orders/{orderId}/plans")
                || path.equals("/api/tenants/{tenantId}/holds")
                || path.equals("/api/tenants/{tenantId}/holds/{holdId}")
                || path.equals("/api/tenants/{tenantId}/holds/{holdId}/confirm")
                || path.equals("/api/tenants/{tenantId}/appointments")
                || path.equals("/api/tenants/{tenantId}/appointments/{appointmentId}")
                || path.equals("/api/tenants/{tenantId}/appointments/{appointmentId}/change-plans")
                || path.equals("/api/tenants/{tenantId}/appointments/{appointmentId}/cancel")
                || path.equals("/api/tenants/{tenantId}/appointments/{appointmentId}/reschedule")
                || path.equals("/api/tenants/{tenantId}/booking-operations/{operationType}")
                || path.startsWith("/api/tenants/{tenantId}/waitlist/")
                || path.startsWith("/api/tenants/{tenantId}/agent-runs")) return;
            op.setTags(List.of(path.contains("exam-items") || path.contains("/rooms") || path.contains("/equipment") || path.endsWith("/resource") || path.endsWith("/qualifications") ? "医疗资源与规则" : "机构与用户"));
            if(op.getSummary()==null)op.setSummary(method+" "+path);
            if(op.getDescription()==null)op.setDescription("以实际数据库为权威。"+(login?"获取不透明会话令牌。":"需要有效会话。")
                +(login?"输入格式非法400，凭据或有效状态错误401。":self?"仅当前主体自身，不要求ADMIN。":patientMe?"仅PATIENT本人；patientId来自服务端会话，不能由路径/请求体指定他人。":patientRead?"ADMIN可读本租户；PATIENT仅可读本人，服务端从当前身份判范围；EXAM_STAFF不可读。":scopedRead?"ADMIN可读本租户该对象；EXAM_STAFF仅可读本人档案或本科室，服务端从当前身份判范围。":patientPassword?"仅PATIENT本人；必须验证当前密码，新密码不得相同；成功后密码hash/账号version/全部会话同事务更新，当前token失效。":"仅本租户ADMIN；路径/正文不能授予身份。")
                +" 修改使用expectedVersion时，成功使版本增加，陈旧版本409。未知写入结果先按ID或业务编码回查，重复409不代表回执重放。列表非快照；科室/资源对象仍需同租户与路径范围校验。");
            if(path.endsWith("/password"))op.setDescription("仅本机构ADMIN。BCrypt事务外计算，正式事务重核权限，密码hash/账号version/全部目标会话撤销一起提交；不回显密码，不改变角色或active，旧token不复活。重设自己密码后当前token失效。未知响应先查账号版本，不能凭409证明首次成功，禁止自动换版本覆盖。");
            if(patientPassword)op.setDescription("仅PATIENT本人。当前密码先BCrypt校验，新密码不得相同；密码hash/账号version/全部会话在同一事务更新，当前token及所有旧token失效；不提供找回密码、管理员代改或修改他人密码。");
            String success=path.equals("/api/auth/logout")||patientPassword?"204":method==PathItem.HttpMethod.POST && !login?"201":"200";
            if(!success.equals("200")) {
                var response=op.getResponses().remove("200");
                op.getResponses().addApiResponse(success,success.equals("204")?new ApiResponse().description("退出成功，无响应体"):response==null?new ApiResponse().description("创建成功，Location为详情路径"):response.description("创建成功，Location为详情路径"));
            }
            for(var code : List.of("400","401","403","404","409","500")) {
                if((login || self) && (code.equals("403") || code.equals("404") || code.equals("409"))) continue;
                String description=switch(code) {
                    case "400" -> "参数、字段或格式非法";
                    case "401" -> "会话缺失、撤销或过期";
                    case "403" -> "角色无权或跨租户";
                    case "404" -> "本租户/科室下对象不存在";
                    case "409" -> "重复业务编码、绑定或版本冲突（适用写操作）";
                    default -> "数据库等内部异常，事务回滚";
                };
                if(!code.equals("409") || method!=PathItem.HttpMethod.GET)
                    op.getResponses().addApiResponse(code,new ApiResponse().description(description));
            }
            if(login) op.getResponses().addApiResponse("429",
                new ApiResponse().description("连续登录失败达到阈值；按 Retry-After 秒数后再试，错误凭据不区分账号存在性"));
            if(patientPassword) op.getResponses().addApiResponse("429",
                new ApiResponse().description("连续当前密码错误达到阈值；按 Retry-After 秒数后再试，成功改密或管理员重设会清除计数"));
            if(op.getParameters()!=null) for(var p:op.getParameters()) {
                if(p.getName().equals("limit")) p.getSchema().minimum(BigDecimal.ONE).maximum(BigDecimal.valueOf(100));
                if(p.getName().equals("offset")) p.getSchema().minimum(BigDecimal.ZERO).maximum(BigDecimal.valueOf(10000));
                if(p.getName().equals("Authorization")) p.setDescription("Bearer <登录返回的token>");
            }
            if(op.getParameters()!=null) op.getParameters().removeIf(p->p.getName().equals("Authorization"));
            if(method!=PathItem.HttpMethod.PUT && method!=PathItem.HttpMethod.POST) return;
            Schema<?> schema=null;
            if(path.endsWith("/capabilities")) schema=object("expectedVersion",version(),"codes",new ArraySchema()
                .items(new StringSchema().pattern("^[a-z][a-z0-9-]{1,31}$")).maxItems(100).uniqueItems(true));
            if(path.endsWith("/qualifications")) schema=object("expectedVersion",version(),"examItemIds",ids(),"equipmentIds",ids());
            if(path.endsWith("/occupation-offsets")) {
                schema=object("expectedVersion",version(),"offsets",new ArraySchema().minItems(4).maxItems(4).items(object(
                    "resourceKind",new StringSchema()._enum(List.of("EQUIPMENT","STAFF","ROOM","PATIENT")),
                    "beforeSeconds",new IntegerSchema().minimum(BigDecimal.ZERO).maximum(BigDecimal.valueOf(Integer.MAX_VALUE)),
                    "afterSeconds",new IntegerSchema().minimum(BigDecimal.ZERO).maximum(BigDecimal.valueOf(Integer.MAX_VALUE)))));
                schema.setDescription("四类各一项且不得重复，完整原子替换；configured=false/offsets=[]是未配置，不是零偏移；共享exam_item.version。");
            }
            if(path.endsWith("/resource-requirements")) {
                schema=object("expectedVersion",version(),"roomQuantity",new IntegerSchema().minimum(BigDecimal.ZERO).maximum(BigDecimal.valueOf(100)),
                    "equipment",new ArraySchema().maxItems(100).items(object("capabilityCode",code(),"quantity",new IntegerSchema().minimum(BigDecimal.ONE).maximum(BigDecimal.valueOf(100)))),
                    "staff",new ArraySchema().maxItems(2).items(object("kind",kind(),"quantity",new IntegerSchema().minimum(BigDecimal.ONE).maximum(BigDecimal.valueOf(100)))));
                schema.setDescription("设备能力码/人员kind各自不得重复；房间、设备和人员不可三类全空。配置需求不代表资源分配，configured=false表示尚未配置。");
            }
            if(path.endsWith("/compatible-equipment")) schema=object("expectedVersion",version(),"equipmentIds",ids());
            if(path.endsWith("/supported-exam-items")) schema=object("expectedVersion",version(),"examItemIds",ids());
            if(path.endsWith("/service-duration")) schema=object("expectedVersion",version(),"serviceDurationSeconds",
                new IntegerSchema().minimum(BigDecimal.ONE).maximum(BigDecimal.valueOf(Integer.MAX_VALUE)).example(61)
                    .description("精确整数秒，不舍入；未配置GET为null，PUT不允许null。存储范围不等于临床上限。"));
            if(path.endsWith("/resource")) schema=method==PathItem.HttpMethod.POST
                ? object("kind",kind()) : object("kind",kind(),"expectedVersion",version());
            if(path.endsWith("/exam-items") && method==PathItem.HttpMethod.POST)
                schema=object("code",code(),"name",name(),"categoryCode",code(),"description",description());
            if(path.matches(".*/exam-items/\\{id}"))
                schema=object("name",name(),"categoryCode",code(),"description",description(),"expectedVersion",version());
            if(schema!=null) op.setRequestBody(new RequestBody().required(true).content(new Content()
                .addMediaType("application/json",new MediaType().schema(schema))));
        }));
        };
    }
    private static Schema<?> version(){return new IntegerSchema().format("int64").minimum(BigDecimal.ONE)
        .example(1).description("读取对象时获得的版本，共用聚合版本。");}
    private static Schema<?> ids(){return new ArraySchema().items(new StringSchema().format("uuid"))
        .maxItems(100).uniqueItems(true).description("同租户对象ID，空数组清空集合。");}
    private static Schema<?> kind(){return new StringSchema()._enum(List.of("DOCTOR","TECHNICIAN")).example("TECHNICIAN");}
    private static Schema<?> code(){return new StringSchema().pattern("^[a-z][a-z0-9-]{1,31}$").maxLength(32).example("imaging");}
    private static Schema<?> name(){return new StringSchema().minLength(1).maxLength(120).example("合成检查");}
    private static Schema<?> description(){return new StringSchema().maxLength(2000).example("合成服务说明，可为空字符串");}
    private static Schema<?> object(Object... pairs) {
        var schema=new ObjectSchema();schema.setAdditionalProperties(false);
        for(int i=0;i<pairs.length;i+=2) {
            schema.addProperty((String)pairs[i],(Schema<?>)pairs[i+1]);
            schema.addRequiredItem((String)pairs[i]);
        }
        return schema;
    }
}
