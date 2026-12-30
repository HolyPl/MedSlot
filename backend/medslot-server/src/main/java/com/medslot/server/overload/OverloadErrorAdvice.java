package com.medslot.server.overload;
import com.medslot.infrastructure.overload.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.ResponseEntity;
import java.util.Map;
@RestControllerAdvice
public class OverloadErrorAdvice {
 @ExceptionHandler(HighCostAdmission.Rejected.class)
 ResponseEntity<?> rejected(HighCostAdmission.Rejected e){return ResponseEntity.status(e.status()).header("Cache-Control","no-store").header("Retry-After",""+e.retrySeconds()).body(Map.of("code",e.code(),"reason",e.code()));}
 @ExceptionHandler(ComputeAdmission.Busy.class)
 ResponseEntity<?> busy(ComputeAdmission.Busy e){return ResponseEntity.status(503).header("Cache-Control","no-store").header("Retry-After","1").body(Map.of("code","COMPUTE_BUSY","reason","COMPUTE_BUSY"));}
}
