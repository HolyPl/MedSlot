package com.medslot.server.notification;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.domain.agent.AgentEventStreamModel.StreamProtocolException;
import com.medslot.domain.notification.SolveProgressModel.Kind;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import com.medslot.infrastructure.incident.IncidentService.IncidentException;
import com.medslot.infrastructure.notification.NotificationFailureService;
import com.medslot.infrastructure.notification.PatientNotificationService.NoticeException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.*;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController @Profile("identity")
@ConditionalOnProperty(name="medslot.progress-retry.enabled",havingValue="true",matchIfMissing=true)
@RequestMapping("/api/tenants/{tenantId}") @SecurityRequirement(name="bearerAuth")
@ApiResponses({@ApiResponse(responseCode="400",description="参数或游标非法"),@ApiResponse(responseCode="401",description="登录失效"),@ApiResponse(responseCode="403",description="角色、租户或科室不符"),@ApiResponse(responseCode="404",description="对象不存在或不在本人范围"),@ApiResponse(responseCode="409",description="游标超前、陈旧栅栏或不可重试"),@ApiResponse(responseCode="503",description="权威数据暂不可用")})
public class ProgressRetryController {
    private final SolveProgressSseStreamer streamer;private final NotificationFailureService failures;
    public ProgressRetryController(SolveProgressSseStreamer streamer,NotificationFailureService failures){this.streamer=streamer;this.failures=failures;}
    @Schema(name="NotificationRetryRequest") public record RetryRequest(@Schema(type="string",pattern="0|[1-9][0-9]{0,18}",requiredMode=Schema.RequiredMode.REQUIRED)String expectedFence) {}
    @Schema(name="NotificationFailureItem") public record JobItem(UUID jobRef,String kind,String state,int attempts,String fence,String reason,boolean canRetry,java.time.Instant dueAt,java.time.Instant createdAt) {}
    @Schema(name="NotificationFailurePage") public record JobPage(List<JobItem> items,@Schema(nullable=true)String nextCursor) {}
    @Schema(name="NotificationRetryReceipt") public record RetryReceipt(UUID jobRef,String oldFence,String newFence,String decision,java.time.Instant decidedAt,boolean replayed) {}
    @Schema(name="ProgressRetryError") public record Error(String code,String message) {}
    @GetMapping(value="/exam-orders/{orderId}/plan-progress/{progressId}/events",produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary="恢复本人普通预约求解进度",description="仅PATIENT本人订单。X-Progress-Id登记前404；进度仅表示计划生成，未预占。Last-Event-ID为BOOKING/UUID/十进制序号；支持snapshot/reset和最多64条连续重放，终态追平204。掉线不取消同步请求。")
    @ApiResponses({@ApiResponse(responseCode="200",description="有界SSE连接，no-store"),@ApiResponse(responseCode="204",description="终态已追平"),@ApiResponse(responseCode="429",description="本人2条/实例32条连接已满")})
    public ResponseEntity<SseEmitter> booking(@AuthenticationPrincipal Actor actor,@PathVariable UUID tenantId,@PathVariable UUID orderId,@PathVariable UUID progressId,
        @RequestHeader(value="Last-Event-ID",required=false)String cursor,HttpServletRequest request){noQuery(request);return stream(actor,tenantId,Kind.BOOKING,orderId,progressId,cursor);}
    @GetMapping(value="/incidents/{incidentId}/recovery-plans/{jobId}/events",produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary="恢复事故重排求解进度",description="仅原事故范围OPERATOR，重验科室、组、代次和任务关联。Last-Event-ID为RECOVERY/UUID/十进制序号。失效仅提示重新查询；不含患者、候选或审批信息。")
    @ApiResponses({@ApiResponse(responseCode="200",description="有界SSE连接"),@ApiResponse(responseCode="204",description="终态已追平"),@ApiResponse(responseCode="429",description="连接数已满")})
    public ResponseEntity<SseEmitter> recovery(@AuthenticationPrincipal Actor actor,@PathVariable UUID tenantId,@PathVariable UUID incidentId,@PathVariable UUID jobId,
        @RequestHeader(value="Last-Event-ID",required=false)String cursor,HttpServletRequest request){noQuery(request);return stream(actor,tenantId,Kind.RECOVERY,incidentId,jobId,cursor);}
    private ResponseEntity<SseEmitter> stream(Actor actor,UUID tenant,Kind kind,UUID subject,UUID id,String cursor) {
        var open=streamer.open(actor,tenant,kind,subject,id,cursor);
        if(open.noContent())return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("X-Accel-Buffering","no").body(open.emitter());
    }
    @GetMapping("/notification-jobs")
    @Operation(summary="查询同租户通知失败任务最小摘要",description="仅ADMIN。默认DEAD，单状态筛选、dueAt/jobRef键集分页，limit1～50。无患者标识、事件ID、正文或载荷；canRetry仅提示。")
    public ResponseEntity<JobPage> jobs(@AuthenticationPrincipal Actor actor,@PathVariable UUID tenantId,
        @RequestParam(defaultValue="DEAD")String state,@RequestParam(defaultValue="20")int limit,@RequestParam(required=false)String cursor,HttpServletRequest request) {
        for(var p:request.getParameterMap().entrySet())if(!Set.of("state","limit","cursor").contains(p.getKey())||p.getValue().length!=1)throw new NoticeException(400,"INVALID_PARAMETER");
        if(cursor!=null&&cursor.length()>512)throw new NoticeException(400,"INVALID_CURSOR");
        var page=failures.list(actor,tenantId,state,limit,cursor);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new JobPage(page.items().stream().map(i->new JobItem(i.jobRef(),i.kind(),i.state(),i.attempts(),i.fence(),i.reason(),i.canRetry(),i.dueAt(),i.createdAt())).toList(),page.nextCursor()));
    }
    @PostMapping("/notification-jobs/{jobRef}/retry")
    @Operation(summary="授权重排一次仍有效的瞬态失败通知",description="仅ADMIN；UUID Idempotency-Key必填，严格正文仅expectedFence十进制字符串。先复核原事实和送达回执，同根推进栅栏并审计；不直接发送或重做预约。每任务仅一次人工重排。")
    @ApiResponses({@ApiResponse(responseCode="202",description="已重排"),@ApiResponse(responseCode="200",description="同键同体原回执")})
    public ResponseEntity<RetryReceipt> retry(@AuthenticationPrincipal Actor actor,@PathVariable UUID tenantId,@PathVariable UUID jobRef,
        @RequestHeader(value="Idempotency-Key",required=false)String command,@RequestBody JsonNode body,HttpServletRequest request) {
        noQuery(request);
        if(body==null||!body.isObject()||body.size()!=1||!body.path("expectedFence").isTextual())throw new NoticeException(400,"INVALID_RETRY_BODY");
        UUID key=uuid(command);
        var result=failures.retry(actor,tenantId,jobRef,key,body.path("expectedFence").asText());
        return ResponseEntity.status(result.replayed()?200:202).cacheControl(CacheControl.noStore()).body(new RetryReceipt(result.jobRef(),result.oldFence(),result.newFence(),result.decision(),result.decidedAt(),result.replayed()));
    }
    public static UUID uuid(String value){
        if(value==null||!value.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"))throw new NoticeException(400,"INVALID_UUID_HEADER");
        return UUID.fromString(value);
    }
    private static void noQuery(HttpServletRequest request){if(!request.getParameterMap().isEmpty())throw new NoticeException(400,"INVALID_PARAMETER");}
    private ResponseEntity<Error> error(int status,String code){return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore()).body(new Error(code,code));}
    @ExceptionHandler(NoticeException.class) ResponseEntity<Error> notice(NoticeException e){return error(e.status(),e.code());}
    @ExceptionHandler(StreamProtocolException.class) ResponseEntity<Error> cursor(StreamProtocolException e){return error(e.httpStatus(),e.code());}
    @ExceptionHandler(IncidentException.class) ResponseEntity<Error> incident(IncidentException e){return error(e.httpStatus(),e.code());}
    @ExceptionHandler(IdentityService.Denied.class) ResponseEntity<Error> forbidden(){return error(403,"FORBIDDEN");}
    @ExceptionHandler({org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class,org.springframework.http.converter.HttpMessageNotReadableException.class}) ResponseEntity<Error> invalid(){return error(400,"INVALID_PARAMETER");}
    @ExceptionHandler({org.springframework.dao.DataAccessException.class,IdentityService.ClockUncertain.class,IdentityService.SnapshotUnavailable.class}) ResponseEntity<Error> unavailable(){return error(503,"AUTHORITY_UNAVAILABLE");}
}
