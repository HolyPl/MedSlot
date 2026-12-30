package com.medslot.server.notification;

import com.medslot.infrastructure.identity.IdentityService.Actor;
import com.medslot.infrastructure.notification.PatientNotificationService;
import com.medslot.infrastructure.notification.PatientNotificationService.*;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.*;
import java.time.Instant;
import org.springframework.context.annotation.Profile;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController @Profile("identity")
@RequestMapping("/api/tenants/{tenantId}/notifications")
@SecurityRequirement(name="bearerAuth")
@Tag(name="患者站内通知",description="仅PATIENT本人，权威业务提交后的站内通知；通知不授予交易权限。")
@ApiResponses({@ApiResponse(responseCode="200",description="本人通知结果，Cache-Control: no-store"),
    @ApiResponse(responseCode="400",content=@io.swagger.v3.oas.annotations.media.Content(schema=@Schema(implementation=Error.class)),description="参数或游标非法"),@ApiResponse(responseCode="401",content=@io.swagger.v3.oas.annotations.media.Content(schema=@Schema(implementation=Error.class)),description="未认证或原登录失效"),
    @ApiResponse(responseCode="403",content=@io.swagger.v3.oas.annotations.media.Content(schema=@Schema(implementation=Error.class)),description="角色或租户不符"),@ApiResponse(responseCode="404",content=@io.swagger.v3.oas.annotations.media.Content(schema=@Schema(implementation=Error.class)),description="他人通知或不存在"),
    @ApiResponse(responseCode="503",content=@io.swagger.v3.oas.annotations.media.Content(schema=@Schema(implementation=Error.class)),description="数据库不可用或过载，请稍后查询")})
public final class PatientNotificationController {
    private final PatientNotificationService service;
    @Schema(name="PatientNoticeItem") public record NoticeItem(UUID id,String kind,String topicType,UUID objectId,
        @Schema(description="十进制字符串版本",example="1") String objectVersion,Instant deliveredAt,Instant readAt,
        UUID correctionOf,boolean current,Map<String,Object> display){}
    @Schema(name="PatientNoticePage") public record NoticePage(List<NoticeItem> items,String nextCursor,long unreadCount){}
    @Schema(name="PatientNoticeRead") public record NoticeRead(UUID id,Instant readAt){}
    public PatientNotificationController(PatientNotificationService service){this.service=service;}
    @GetMapping
    @Operation(summary="查询本人通知、未读数量和历史分页",description="同一RR快照，limit为1～50；游标绑定本人、租户与筛选。GET不修改已读，不触发业务；历史已取代内容不提供操作入口。版本为十进制字符串。")
    public ResponseEntity<NoticePage> list(@AuthenticationPrincipal Actor actor,@PathVariable UUID tenantId,
        @RequestParam(defaultValue="false") boolean unreadOnly,@RequestParam(defaultValue="20") int limit,
        @RequestParam(required=false) String cursor,HttpServletRequest request) {
        for(var p:request.getParameterMap().entrySet()) if(!Set.of("unreadOnly","limit","cursor").contains(p.getKey())||p.getValue().length!=1)
            throw new NoticeException(400,"INVALID_PARAMETER");
        if(cursor!=null && cursor.length()>512)throw new NoticeException(400,"INVALID_CURSOR");
        Page page=service.list(actor,tenantId,unreadOnly,limit,cursor);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new NoticePage(page.items().stream()
            .map(i->new NoticeItem(i.id(),i.kind(),i.topicType(),i.objectId(),i.objectVersion(),i.deliveredAt(),i.readAt(),i.correctionOf(),i.current(),i.display())).toList(),page.nextCursor(),page.unreadCount()));
    }
    @PutMapping("/{id}/read")
    @Operation(summary="标记本人通知已读",description="无正文。仅首次记录已读时间，重复调用返回同一时间，不影响其他通知、预约、审批或候补。")
    public ResponseEntity<NoticeRead> read(@AuthenticationPrincipal Actor actor,@PathVariable UUID tenantId,@PathVariable UUID id,HttpServletRequest request) throws IOException {
        if(!request.getParameterMap().isEmpty()||request.getInputStream().read()!=-1)throw new NoticeException(400,"BODY_NOT_ALLOWED");
        var result=service.markRead(actor,tenantId,id);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new NoticeRead(result.id(),result.readAt()));
    }
    @Schema(name="PatientNoticeError") public record Error(String code,String message){}
    @ExceptionHandler(NoticeException.class) ResponseEntity<Error> denied(NoticeException e){return ResponseEntity.status(e.status()).cacheControl(CacheControl.noStore()).body(new Error(e.code(),e.getMessage()));}
    @ExceptionHandler(org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class)
    ResponseEntity<Error> invalidParameter(){return denied(new NoticeException(400,"INVALID_PARAMETER"));}
    @ExceptionHandler({org.springframework.dao.DataAccessException.class,com.medslot.infrastructure.identity.IdentityService.ClockUncertain.class}) ResponseEntity<Error> unavailable(){return ResponseEntity.status(503).cacheControl(CacheControl.noStore()).body(new Error("NOTICE_UNAVAILABLE","请稍后重试查询"));}
}
