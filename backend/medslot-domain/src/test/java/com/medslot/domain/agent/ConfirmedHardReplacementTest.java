package com.medslot.domain.agent;

import com.medslot.domain.agent.ConstraintIr.*;
import com.medslot.domain.agent.ConstraintPatchEngine.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class ConfirmedHardReplacementTest {
    @ParameterizedTest @ValueSource(booleans={false,true})
    void sameNonTighteningEditRequiresHostConsentOnlyForConfirmedHard(boolean confirmed) {
        var ref=new SourceRef("turn",0,1,"x");
        var entry=new ConstraintEntry("c1",ConstraintType.LATEST_FINISH,Set.of("i1"),
            ConstraintValue.ofInstant(Instant.parse("2030-01-02T10:00:00Z"),true),Strength.HARD,
            confirmed?Source.USER_CONFIRMED:Source.USER_DRAFT,ref,Scope.CURRENT_RUN,1,Status.ACTIVE,RelaxationPolicy.USER_CONFIRM_REQUIRED);
        var set=new ConstraintSet(ConstraintIr.SCHEMA_VERSION,"s",1L,"o1",1,Set.of("i1"),"a".repeat(64),ZoneOffset.UTC,Instant.parse("2030-01-01T00:00:00Z"),List.of(entry),List.of(),Set.of(),List.of());
        var patch=new PatchRequest("replace",set.version(),set.canonicalDigest(),List.of(PatchOp.replace("c1",ConstraintValue.ofInstant(Instant.parse("2030-01-02T10:10:00Z"),true),null,null)),ref,null);
        var result=ConstraintPatchEngine.apply("actor","session",set,patch,new IdempotencyLedger());
        assertEquals(confirmed?PatchStatus.CONFIRMATION_REQUIRED:PatchStatus.APPLIED,result.status());
        if(confirmed){assertEquals(set,result.resultingSet());assertEquals(set.canonicalDigest(),result.resultingSet().canonicalDigest());}
    }
}
