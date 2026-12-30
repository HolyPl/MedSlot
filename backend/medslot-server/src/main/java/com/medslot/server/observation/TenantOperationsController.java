package com.medslot.server.observation;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import com.medslot.infrastructure.observation.*;
import com.medslot.infrastructure.observation.Observation.*;
import io.swagger.v3.oas.annotations.*;
import io.swagger.v3.oas.annotations.responses.*;
import java.time.Instant;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import jakarta.servlet.http.HttpServletRequest;
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name="medslot.observation.enabled",havingValue="true",matchIfMissing=true)
@RestController @Profile("identity") @RequestMapping("/api/tenants/{tenantId}/operations")
@io.swagger.v3.oas.annotations.tags.Tag(name="机构运行观测",description="仅本机构ADMIN；24小时最小持久采样，不承担授权或业务成功证明。")
@ApiResponses({@ApiResponse(responseCode="400",description="参数、枚举、时间窗口或绑定游标非法"),@ApiResponse(responseCode="401",description="未登录或会话已失效"),@ApiResponse(responseCode="403",description="非ADMIN或跨租户"),@ApiResponse(responseCode="503",description="数据库暂不可用，不伪造空摘要")})
public class TenantOperationsController {
 private final TenantOperationsService service;
 public TenantOperationsController(TenantOperationsService service){this.service=service;}
 @GetMapping("/summary") @io.swagger.v3.oas.annotations.Operation(summary="本机构运行摘要",description="仅ADMIN。同一PG时间聚合本机构四类队列互斥状态；近5分钟HTTP根完成持久样本的吞吐、失败数及nearest-rank P95。无样本延迟为null；不披露全局负载、实例地址或患者详情。模型Token为NOT_RUN。")
 public ResponseEntity<TenantOperationsService.TenantOperationSummary> summary(@AuthenticationPrincipal Actor actor,@PathVariable UUID tenantId,HttpServletRequest request){if(!request.getParameterMap().isEmpty())throw new IllegalArgumentException();return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.summary(actor,tenantId));}
 @GetMapping("/events") @io.swagger.v3.oas.annotations.Operation(summary="本机构异常及Trace查询",description="仅ADMIN。默认最近1小时异常；指定traceId返回该机构链路阶段，跨租户trace为空。from/to范围最多24小时，固定窗口键集游标绑定租户及规范过滤条件；limit默认20、最多50。id/elapsedUs是int64十进制字符串。不返回实体引用、正文、SQL、堆栈或凭证。")
 public ResponseEntity<TenantOperationsService.TenantOperationPage> events(@AuthenticationPrincipal Actor actor,@PathVariable UUID tenantId,
  @RequestParam(required=false)UUID traceId,@RequestParam(required=false)Observation.Operation operation,@RequestParam(required=false)Outcome outcome,
  @RequestParam(required=false)Instant from,@RequestParam(required=false)Instant to,@RequestParam(defaultValue="20")int limit,@RequestParam(required=false)String cursor,HttpServletRequest request){
  for(var e:request.getParameterMap().entrySet())if(!Set.of("traceId","operation","outcome","from","to","limit","cursor").contains(e.getKey())||e.getValue().length!=1)throw new IllegalArgumentException();
  return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.events(actor,tenantId,traceId,operation,outcome,from,to,limit,cursor));
 }
 @io.swagger.v3.oas.annotations.media.Schema(name="TenantOperationError")
 public record Error(String code) {}
 @ExceptionHandler(IdentityService.Denied.class) ResponseEntity<Error> denied(){return ResponseEntity.status(403).cacheControl(CacheControl.noStore()).body(new Error("FORBIDDEN"));}
 @ExceptionHandler({IllegalArgumentException.class,org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class}) ResponseEntity<Error> invalid(){return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).body(new Error("INVALID_QUERY"));}
 @ExceptionHandler({org.springframework.dao.DataAccessException.class,org.springframework.transaction.TransactionException.class,com.medslot.server.identity.IdentityConfiguration.DbPoolOverloadedException.class}) ResponseEntity<Error> unavailable(){return ResponseEntity.status(503).cacheControl(CacheControl.noStore()).body(new Error("SOURCE_UNAVAILABLE"));}
}
