package com.coding.common.audit;

import com.coding.data.models.system.PlatformAuditLog;
import java.util.HashMap;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class AuditTrailTest {
    @Test void preservesVerifiedOwnerAndActualIdentityWithoutLeakingIntoNextTask() {
        var headers = new HashMap<String,String>();
        try (var api = AuditTrail.open("client", null)) {
            String request = AuditTrail.requestId();
            assertThat(request).isNotEqualTo("client");
            AuditTrail.execution(81L);
            try (var server = AuditTrail.open(request,headers::put)) {
                AuditTrail.verifying(() -> { AuditTrail.identity("ADMIN"); return null; });
                AuditTrail.target("t","c","movie");
                AuditTrail.identity("SA:tn-movie");
            }
            AuditTrail.acceptTarget(headers.get(AuditHeaders.TARGET));
            AuditTrail.identity(headers.get(AuditHeaders.IDENTITY));
            var record = new PlatformAuditLog();
            AuditTrail.apply(record);
            assertThat(record.getTenantId()).isEqualTo("t");
            assertThat(record.getExecutionIdentity()).isEqualTo("SA:tn-movie");
            assertThat(record.getRequestId()).isEqualTo(request);
            assertThat(record.getExecutionId()).isEqualTo("81");
        }
        assertThat(AuditTrail.requestId()).isNull();
        assertThat(AuditTrail.executionId()).isNull();
    }
}
