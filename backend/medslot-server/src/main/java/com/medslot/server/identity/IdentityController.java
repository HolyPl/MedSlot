package com.medslot.server.identity;

import com.medslot.infrastructure.identity.IdentityService;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.*;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;

@RestController
@Profile("identity")
public class IdentityController {
 private final IdentityService service;
 public IdentityController(IdentityService service){this.service=service;}
 public record Credentials(String tenantKey,String username,String password) {}
 public record NewStaffAccount(String username,String password) {}
 public record AccountState(Boolean active,Long expectedVersion) {}
 @io.swagger.v3.oas.annotations.Operation(summary="分页查询本机构全部账号",description="仅ADMIN；含初始管理员、工作人员与患者账号。返回存储active及当前角色/版本，不代表工作人员档案有效状态；不含密码hash或会话令牌。limit为1..100，offset为0..10000，按username/id排序，跨页不是一致快照。")
 @GetMapping("/api/tenants/{tenantId}/accounts") public IdentityService.AccountPage accounts(Authentication a,@PathVariable UUID tenantId,@RequestParam(defaultValue="50") int limit,@RequestParam(defaultValue="0") int offset){return service.accounts((IdentityService.Actor)a.getPrincipal(),tenantId,limit,offset);}
 public record ResetPassword(
  @io.swagger.v3.oas.annotations.media.Schema(requiredMode=io.swagger.v3.oas.annotations.media.Schema.RequiredMode.REQUIRED,accessMode=io.swagger.v3.oas.annotations.media.Schema.AccessMode.WRITE_ONLY,format="password",minLength=12,maxLength=72,description="至少12 Java字符且最多72 UTF-8字节；仅本机合成凭据，不回显") String password,
  @io.swagger.v3.oas.annotations.media.Schema(requiredMode=io.swagger.v3.oas.annotations.media.Schema.RequiredMode.REQUIRED,minimum="1",description="当前账号版本，陈旧409") Long expectedVersion) {}
 @Schema(requiredProperties={"roles","expectedVersion"})
 public record RoleSet(
  @ArraySchema(minItems=1,maxItems=2,uniqueItems=true,schema=@Schema(allowableValues={"ADMIN","EXAM_STAFF"},description="角色码；当前只允许 ADMIN 与 EXAM_STAFF，EXAM_STAFF 必须绑定工作人员档案")) List<String> roles,
  @Schema(requiredMode=Schema.RequiredMode.REQUIRED,minimum="1",description="当前账号版本，陈旧409") Long expectedVersion) {}
 @Operation(summary="ADMIN替换本机构账号角色集合并撤销目标所有会话",description="角色集合非空去重，仅 ADMIN/EXAM_STAFF；EXAM_STAFF 必须绑定工作人员。最后有效ADMIN不能被移除；角色、账号version及全部目标会话撤销同事务。变更自己角色会撤销当前token。未知响应先GET账号核对，409不能证明首次成功。")
 @PutMapping("/api/tenants/{tenantId}/accounts/{id}/roles") public IdentityService.StaffAccount accountRoles(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID id,@RequestBody RoleSet body){return service.replaceAccountRoles((IdentityService.Actor)a.getPrincipal(),tenantId,id,body.roles(),body.expectedVersion());}
 @io.swagger.v3.oas.annotations.Operation(summary="ADMIN重设本机构账号密码并撤销目标所有会话",description="BCrypt在事务外计算，写事务重新验证权限；hash/version及全部会话撤销原子提交。不改变active或角色，停用账号不会复活。可重设自己的密码，提交后当前token失效；未知响应先查账号版本，不能用409推断首次成功，不自动重试。")
 @PutMapping("/api/tenants/{tenantId}/accounts/{id}/password") public IdentityService.StaffAccount resetPassword(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID id,@RequestBody ResetPassword body){return service.resetAccountPassword((IdentityService.Actor)a.getPrincipal(),tenantId,id,body.password(),body.expectedVersion());}
 @GetMapping("/api/tenants/{tenantId}/accounts/{id}") public IdentityService.StaffAccount account(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID id){return service.account((IdentityService.Actor)a.getPrincipal(),tenantId,id);}
 @PatchMapping("/api/tenants/{tenantId}/accounts/{id}") public IdentityService.StaffAccount accountState(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID id,@RequestBody AccountState body){return service.setAccountActive((IdentityService.Actor)a.getPrincipal(),tenantId,id,body.active(),body.expectedVersion());}
 @PostMapping("/api/tenants/{tenantId}/staff/{staffId}/account") public ResponseEntity<IdentityService.StaffAccount> createStaffAccount(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID staffId,@RequestBody NewStaffAccount body){
  return ResponseEntity.created(java.net.URI.create("/api/tenants/"+tenantId+"/staff/"+staffId+"/account")).body(service.createStaffAccount((IdentityService.Actor)a.getPrincipal(),tenantId,staffId,body.username(),body.password()));
 }
 @GetMapping("/api/tenants/{tenantId}/staff/{staffId}/account") public IdentityService.StaffAccount staffAccount(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID staffId){return service.staffAccount((IdentityService.Actor)a.getPrincipal(),tenantId,staffId);}
 @GetMapping("/api/auth/me") public IdentityService.Self me(Authentication a){return service.currentIdentity((IdentityService.Actor)a.getPrincipal());}
 public record NewPatient(String code,String name) {}
 public record EditPatient(String name,Long expectedVersion) {}
 @Schema(requiredProperties={"currentPassword","newPassword"})
 public record PatientPasswordChange(
  @Schema(requiredMode=Schema.RequiredMode.REQUIRED,accessMode=Schema.AccessMode.WRITE_ONLY,format="password",minLength=12,maxLength=72,description="当前密码，仅请求，不回显") String currentPassword,
  @Schema(requiredMode=Schema.RequiredMode.REQUIRED,accessMode=Schema.AccessMode.WRITE_ONLY,format="password",minLength=12,maxLength=72,description="新密码，至少12 Java字符且最多72 UTF-8字节，不得与当前密码相同") String newPassword) {}
 @Operation(summary="PATIENT修改本人密码并撤销全部会话",description="仅有效PATIENT；必须提供当前密码，新密码不得与当前相同。成功后BCrypt更新密码、账号version加一、撤销该账号全部会话，当前token立即失效；不提供找回密码或修改他人密码。")
 @PutMapping("/api/tenants/{tenantId}/patients/me/password") public ResponseEntity<Void> changePatientPassword(Authentication a,@PathVariable UUID tenantId,@RequestBody PatientPasswordChange body){
  service.changePatientPassword((IdentityService.Actor)a.getPrincipal(),tenantId,body.currentPassword(),body.newPassword());
  return ResponseEntity.noContent().build();
 }
 @Schema(requiredProperties={"username","password"})
 public record NewPatientAccount(
  @Schema(requiredMode=Schema.RequiredMode.REQUIRED,description="机构内唯一登录名，非空白且不自动trim") String username,
  @Schema(requiredMode=Schema.RequiredMode.REQUIRED,accessMode=Schema.AccessMode.WRITE_ONLY,format="password",minLength=12,maxLength=72,description="至少12 Java字符且最多72 UTF-8字节，仅请求，不回显") String password) {}
 @Operation(summary="PATIENT查询本人患者档案",description="仅有效PATIENT主体；范围来自服务端会话的patientId，不接受路径/请求体指定他人。ADMIN/EXAM_STAFF不由此接口读取。")
 @GetMapping("/api/tenants/{tenantId}/patients/me") public IdentityService.Patient patientMe(Authentication a,@PathVariable UUID tenantId){
  return service.patientMe((IdentityService.Actor)a.getPrincipal(),tenantId);
 }
 @Operation(summary="ADMIN为患者创建登录账号",description="仅本机构ADMIN；一名患者至多一个账号，固定PATIENT角色，不允许客户端指定角色；账号不能同时绑定staff。用户名机构内唯一，密码BCrypt事务外计算，失败整笔回滚。")
 @PostMapping("/api/tenants/{tenantId}/patients/{patientId}/account") public ResponseEntity<IdentityService.PatientAccount> createPatientAccount(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID patientId,@RequestBody NewPatientAccount body){
  var result=service.createPatientAccount((IdentityService.Actor)a.getPrincipal(),tenantId,patientId,body.username(),body.password());
  return ResponseEntity.created(java.net.URI.create("/api/tenants/"+tenantId+"/patients/"+patientId+"/account")).body(result);
 }
 @Operation(summary="ADMIN查询患者登录账号",description="仅本机构ADMIN；返回principalId/patientId/username/roles/active/version，不返回密码/hash/会话。")
 @GetMapping("/api/tenants/{tenantId}/patients/{patientId}/account") public IdentityService.PatientAccount patientAccount(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID patientId){
  return service.patientAccount((IdentityService.Actor)a.getPrincipal(),tenantId,patientId);
 }
 @Operation(summary="ADMIN分页查询本机构认证安全事件",description="仅本租户ADMIN；按created_at倒序返回登录成功/失败、改密、账号启停、角色变更、患者/工作人员账号创建等安全事件；不返回密码、hash、token或敏感请求体。limit默认50且1..100，offset默认0且0..10000；无total。")
 @GetMapping("/api/tenants/{tenantId}/auth-events") public IdentityService.AuthEventPage authEvents(Authentication a,@PathVariable UUID tenantId,@RequestParam(defaultValue="50") int limit,@RequestParam(defaultValue="0") int offset){
  return service.authEvents((IdentityService.Actor)a.getPrincipal(),tenantId,limit,offset);
 }
 @PatchMapping("/api/tenants/{tenantId}/patients/{id}") public IdentityService.Patient editPatient(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID id,@RequestBody EditPatient body){
  return service.editPatient((IdentityService.Actor)a.getPrincipal(),tenantId,id,body.name(),body.expectedVersion());
 }
 @PostMapping("/api/tenants/{tenantId}/patients") public ResponseEntity<IdentityService.Patient> createPatient(Authentication a,@PathVariable UUID tenantId,@RequestBody NewPatient body){
  var result=service.createPatient((IdentityService.Actor)a.getPrincipal(),tenantId,body.code(),body.name());
  return ResponseEntity.created(java.net.URI.create("/api/tenants/"+tenantId+"/patients/"+result.id())).body(result);
 }
 @GetMapping("/api/tenants/{tenantId}/patients") public IdentityService.PatientPage patients(Authentication a,@PathVariable UUID tenantId,@RequestParam(defaultValue="50") int limit,@RequestParam(defaultValue="0") int offset){return service.patients((IdentityService.Actor)a.getPrincipal(),tenantId,limit,offset);}
 @GetMapping("/api/tenants/{tenantId}/patients/{id}") public IdentityService.Patient patient(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID id){return service.patient((IdentityService.Actor)a.getPrincipal(),tenantId,id);}
 @GetMapping("/api/tenants/{tenantId}/patients/by-code/{code}") public IdentityService.Patient patientByCode(Authentication a,@PathVariable UUID tenantId,@PathVariable String code){return service.patientByCode((IdentityService.Actor)a.getPrincipal(),tenantId,code);}
 public record Rename(String name,Long expectedVersion) {}
 public record NewDepartment(String code,String name) {}
 public record RenameDepartment(String name,Long expectedVersion) {}
 public record NewEquipment(String code,String name,String typeCode) {}
 public record EditEquipment(String name,String typeCode,Long expectedVersion) {}
 @PatchMapping("/api/tenants/{tenantId}/departments/{departmentId}/equipment/{id}") public IdentityService.Equipment editEquipment(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID departmentId,@PathVariable UUID id,@RequestBody EditEquipment body){
  return service.editEquipment((IdentityService.Actor)a.getPrincipal(),tenantId,departmentId,id,body.name(),body.typeCode(),body.expectedVersion());
 }
 public record NewStaff(String code,String name) {}
 public record NewRoom(String code,String name) {}
 public record EditRoom(String name,Long expectedVersion) {}
 @PatchMapping("/api/tenants/{tenantId}/departments/{departmentId}/rooms/{id}") public IdentityService.ExamRoom editRoom(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID departmentId,@PathVariable UUID id,@RequestBody EditRoom body){
  return service.editRoom((IdentityService.Actor)a.getPrincipal(),tenantId,departmentId,id,body.name(),body.expectedVersion());
 }
 public record EditStaff(String name,Long expectedVersion) {}
 @Schema(requiredProperties={"active","expectedVersion"})
 public record StaffStatusUpdate(
  @Schema(requiredMode=Schema.RequiredMode.REQUIRED,description="true启用、false停用；停用或启用都会撤销该人员账号全部未撤销会话，不删除档案/D资源/角色") Boolean active,
  @Schema(requiredMode=Schema.RequiredMode.REQUIRED,minimum="1",description="工作人员版本，陈旧409") Long expectedVersion) {}
 @Operation(summary="ADMIN查询工作人员启停状态",description="仅本机构ADMIN；返回staffId/tenantId/departmentId/active/version。停用后登录与旧会话拒绝，档案和D资源不删除。")
 @GetMapping("/api/tenants/{tenantId}/departments/{departmentId}/staff/{id}/status") public IdentityService.StaffStatus staffStatus(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID departmentId,@PathVariable UUID id){
  return service.staffStatus((IdentityService.Actor)a.getPrincipal(),tenantId,departmentId,id);
 }
 @Operation(summary="ADMIN启停工作人员并撤销其账号会话",description="仅本机构ADMIN；active与expectedVersion必填。停用/启用同事务推进staff_member.version并撤销关联账号全部未撤销会话；停用最后有效ADMIN的staff档案409；不删除档案、D资源或角色，启用不复活旧token。")
 @PatchMapping("/api/tenants/{tenantId}/departments/{departmentId}/staff/{id}/status") public IdentityService.StaffStatus setStaffStatus(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID departmentId,@PathVariable UUID id,@RequestBody StaffStatusUpdate body){
  return service.setStaffActive((IdentityService.Actor)a.getPrincipal(),tenantId,departmentId,id,body.active(),body.expectedVersion());
 }
 @PatchMapping("/api/tenants/{tenantId}/departments/{departmentId}/staff/{id}") public IdentityService.StaffMember editStaff(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID departmentId,@PathVariable UUID id,@RequestBody EditStaff body){
  return service.editStaff((IdentityService.Actor)a.getPrincipal(),tenantId,departmentId,id,body.name(),body.expectedVersion());
 }
 @PostMapping("/api/tenants/{tenantId}/departments") public ResponseEntity<IdentityService.Department> createDepartment(Authentication a,@PathVariable UUID tenantId,@RequestBody NewDepartment body){
  var result=service.createDepartment((IdentityService.Actor)a.getPrincipal(),tenantId,body.code(),body.name());
  return ResponseEntity.created(java.net.URI.create("/api/tenants/"+tenantId+"/departments/"+result.id())).body(result);
 }
 @GetMapping("/api/tenants/{tenantId}/departments") public IdentityService.DepartmentPage departments(Authentication a,@PathVariable UUID tenantId,@RequestParam(defaultValue="50") int limit,@RequestParam(defaultValue="0") int offset){return service.departments((IdentityService.Actor)a.getPrincipal(),tenantId,limit,offset);}
 @GetMapping("/api/tenants/{tenantId}/departments/{id}") public IdentityService.Department department(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID id){return service.departmentForActor((IdentityService.Actor)a.getPrincipal(),tenantId,id);}
 @GetMapping("/api/tenants/{tenantId}/departments/by-code/{code}") public IdentityService.Department departmentByCode(Authentication a,@PathVariable UUID tenantId,@PathVariable String code){return service.departmentByCode((IdentityService.Actor)a.getPrincipal(),tenantId,code);}
 @PatchMapping("/api/tenants/{tenantId}/departments/{id}") public IdentityService.Department renameDepartment(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID id,@RequestBody RenameDepartment body){
  return service.renameDepartment((IdentityService.Actor)a.getPrincipal(),tenantId,id,body.name(),body.expectedVersion());
 }
 @PostMapping("/api/tenants/{tenantId}/departments/{departmentId}/rooms") public ResponseEntity<IdentityService.ExamRoom> createRoom(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID departmentId,@RequestBody NewRoom body){
  var result=service.createRoom((IdentityService.Actor)a.getPrincipal(),tenantId,departmentId,body.code(),body.name());
  return ResponseEntity.created(java.net.URI.create("/api/tenants/"+tenantId+"/departments/"+departmentId+"/rooms/"+result.id())).body(result);
 }
 @GetMapping("/api/tenants/{tenantId}/departments/{departmentId}/rooms") public IdentityService.ExamRoomPage rooms(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID departmentId,@RequestParam(defaultValue="50") int limit,@RequestParam(defaultValue="0") int offset){return service.rooms((IdentityService.Actor)a.getPrincipal(),tenantId,departmentId,limit,offset);}
 @GetMapping("/api/tenants/{tenantId}/departments/{departmentId}/rooms/{id}") public IdentityService.ExamRoom room(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID departmentId,@PathVariable UUID id){return service.room((IdentityService.Actor)a.getPrincipal(),tenantId,departmentId,id);}
 @GetMapping("/api/tenants/{tenantId}/departments/{departmentId}/rooms/by-code/{code}") public IdentityService.ExamRoom roomByCode(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID departmentId,@PathVariable String code){return service.roomByCode((IdentityService.Actor)a.getPrincipal(),tenantId,departmentId,code);}
 @PostMapping("/api/tenants/{tenantId}/departments/{departmentId}/staff") public ResponseEntity<IdentityService.StaffMember> createStaff(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID departmentId,@RequestBody NewStaff body){
  var result=service.createStaff((IdentityService.Actor)a.getPrincipal(),tenantId,departmentId,body.code(),body.name());
  return ResponseEntity.created(java.net.URI.create("/api/tenants/"+tenantId+"/departments/"+departmentId+"/staff/"+result.id())).body(result);
 }
 @GetMapping("/api/tenants/{tenantId}/departments/{departmentId}/staff") public IdentityService.StaffMemberPage staffList(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID departmentId,@RequestParam(defaultValue="50") int limit,@RequestParam(defaultValue="0") int offset){return service.staffList((IdentityService.Actor)a.getPrincipal(),tenantId,departmentId,limit,offset);}
 @GetMapping("/api/tenants/{tenantId}/departments/{departmentId}/staff/{id}") public IdentityService.StaffMember staff(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID departmentId,@PathVariable UUID id){return service.staff((IdentityService.Actor)a.getPrincipal(),tenantId,departmentId,id);}
 @GetMapping("/api/tenants/{tenantId}/departments/{departmentId}/staff/by-code/{code}") public IdentityService.StaffMember staffByCode(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID departmentId,@PathVariable String code){return service.staffByCode((IdentityService.Actor)a.getPrincipal(),tenantId,departmentId,code);}
 @PostMapping("/api/tenants/{tenantId}/departments/{departmentId}/equipment") public ResponseEntity<IdentityService.Equipment> createEquipment(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID departmentId,@RequestBody NewEquipment body){
  var result=service.createEquipment((IdentityService.Actor)a.getPrincipal(),tenantId,departmentId,body.code(),body.name(),body.typeCode());
  return ResponseEntity.created(java.net.URI.create("/api/tenants/"+tenantId+"/departments/"+departmentId+"/equipment/"+result.id())).body(result);
 }
 @GetMapping("/api/tenants/{tenantId}/departments/{departmentId}/equipment") public IdentityService.EquipmentPage equipmentList(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID departmentId,@RequestParam(defaultValue="50") int limit,@RequestParam(defaultValue="0") int offset){return service.equipmentList((IdentityService.Actor)a.getPrincipal(),tenantId,departmentId,limit,offset);}
 @GetMapping("/api/tenants/{tenantId}/departments/{departmentId}/equipment/{id}") public IdentityService.Equipment equipment(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID departmentId,@PathVariable UUID id){return service.equipment((IdentityService.Actor)a.getPrincipal(),tenantId,departmentId,id);}
 @GetMapping("/api/tenants/{tenantId}/departments/{departmentId}/equipment/by-code/{code}") public IdentityService.Equipment equipmentByCode(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID departmentId,@PathVariable String code){return service.equipmentByCode((IdentityService.Actor)a.getPrincipal(),tenantId,departmentId,code);}
 @ExceptionHandler(IdentityService.NotFound.class) public ResponseEntity<Void> notFound(){return ResponseEntity.notFound().build();}
 @PatchMapping("/api/tenants/{id}") public IdentityService.Tenant rename(Authentication a,@PathVariable UUID id,@RequestBody Rename body){
  return service.rename((IdentityService.Actor)a.getPrincipal(),id,body.name(),body.expectedVersion());
 }
 @ExceptionHandler(IdentityService.Conflict.class) public ResponseEntity<Void> conflict(){return ResponseEntity.status(409).build();}
 @PostMapping("/api/auth/login") public ResponseEntity<IdentityService.Login> login(@RequestBody Credentials c) {
  try {return ResponseEntity.ok(service.login(c.tenantKey(),c.username(),c.password()));}
  catch(IdentityService.Denied e) {return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();}
  catch(IdentityService.RateLimited e) {return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
    .header(HttpHeaders.RETRY_AFTER,Long.toString(e.retryAfterSeconds())).build();}
 }
 @PostMapping("/api/auth/logout") public ResponseEntity<Void> logout(@RequestHeader("Authorization") String header){service.logout(header.substring(7));return ResponseEntity.noContent().build();}
 @GetMapping("/api/tenants/me") public IdentityService.Tenant mine(Authentication a){var actor=(IdentityService.Actor)a.getPrincipal();return service.tenant(actor,actor.tenantId());}
 @GetMapping("/api/tenants/{id}") public IdentityService.Tenant tenant(Authentication a,@PathVariable UUID id){return service.tenant((IdentityService.Actor)a.getPrincipal(),id);}
 @ExceptionHandler(IdentityService.RateLimited.class) public ResponseEntity<Void> rateLimited(IdentityService.RateLimited e){return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
  .header(HttpHeaders.RETRY_AFTER,Long.toString(e.retryAfterSeconds())).build();}
 @ExceptionHandler(IdentityService.InvalidCredentials.class) public ResponseEntity<Void> invalidCredentials(){return ResponseEntity.status(401).build();}
 @ExceptionHandler(IdentityService.Denied.class) public ResponseEntity<Void> denied(){return ResponseEntity.status(403).build();}
 @ExceptionHandler(IllegalArgumentException.class) public ResponseEntity<Void> invalid(){return ResponseEntity.badRequest().build();}
}

