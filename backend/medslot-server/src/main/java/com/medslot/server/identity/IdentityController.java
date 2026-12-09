package com.medslot.server.identity;

import com.medslot.infrastructure.identity.IdentityService;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.*;

@RestController
@Profile("identity")
public class IdentityController {
 private final IdentityService service;
 public IdentityController(IdentityService service){this.service=service;}
 public record Credentials(String tenantKey,String username,String password) {}
 public record Rename(String name,Long expectedVersion) {}
 public record NewDepartment(String code,String name) {}
 public record RenameDepartment(String name,Long expectedVersion) {}
 public record NewRoom(String code,String name) {}
 @PostMapping("/api/tenants/{tenantId}/departments") public ResponseEntity<IdentityService.Department> createDepartment(Authentication a,@PathVariable UUID tenantId,@RequestBody NewDepartment body){
  var result=service.createDepartment((IdentityService.Actor)a.getPrincipal(),tenantId,body.code(),body.name());
  return ResponseEntity.created(java.net.URI.create("/api/tenants/"+tenantId+"/departments/"+result.id())).body(result);
 }
 @GetMapping("/api/tenants/{tenantId}/departments") public IdentityService.DepartmentPage departments(Authentication a,@PathVariable UUID tenantId,@RequestParam(defaultValue="50") int limit,@RequestParam(defaultValue="0") int offset){return service.departments((IdentityService.Actor)a.getPrincipal(),tenantId,limit,offset);}
 @GetMapping("/api/tenants/{tenantId}/departments/{id}") public IdentityService.Department department(Authentication a,@PathVariable UUID tenantId,@PathVariable UUID id){return service.department((IdentityService.Actor)a.getPrincipal(),tenantId,id);}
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
 @ExceptionHandler(IdentityService.NotFound.class) public ResponseEntity<Void> notFound(){return ResponseEntity.notFound().build();}
 @PatchMapping("/api/tenants/{id}") public IdentityService.Tenant rename(Authentication a,@PathVariable UUID id,@RequestBody Rename body){
  return service.rename((IdentityService.Actor)a.getPrincipal(),id,body.name(),body.expectedVersion());
 }
 @ExceptionHandler(IdentityService.Conflict.class) public ResponseEntity<Void> conflict(){return ResponseEntity.status(409).build();}
 @PostMapping("/api/auth/login") public IdentityService.Login login(@RequestBody Credentials c) {
  try {return service.login(c.tenantKey(),c.username(),c.password());}
  catch(IdentityService.Denied e) {throw new org.springframework.web.server.ResponseStatusException(HttpStatus.UNAUTHORIZED);}
 }
 @PostMapping("/api/auth/logout") public ResponseEntity<Void> logout(@RequestHeader("Authorization") String header){service.logout(header.substring(7));return ResponseEntity.noContent().build();}
 @GetMapping("/api/tenants/me") public IdentityService.Tenant mine(Authentication a){var actor=(IdentityService.Actor)a.getPrincipal();return service.tenant(actor,actor.tenantId());}
 @GetMapping("/api/tenants/{id}") public IdentityService.Tenant tenant(Authentication a,@PathVariable UUID id){return service.tenant((IdentityService.Actor)a.getPrincipal(),id);}
 @ExceptionHandler(IdentityService.Denied.class) public ResponseEntity<Void> denied(){return ResponseEntity.status(403).build();}
 @ExceptionHandler(IllegalArgumentException.class) public ResponseEntity<Void> invalid(){return ResponseEntity.badRequest().build();}
}

