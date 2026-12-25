package com.coding.common.audit;

import com.coding.data.models.system.PlatformAuditLog;
import java.util.HashMap;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/** 验证审计记录中实际执行人和已核验归属的保留。 */
class AuditTrailTest {
    @Test void preservesVerifiedOwnerAndActualIdentityWithoutLeakingIntoNextTask() {
        HashMap<String, String> headers = new HashMap<String,String>();
        try (AuditTrail api = AuditTrail.open("client", null)) {
            String request = AuditTrail.requestId();
            assertThat(request).isNotEqualTo("client");
            AuditTrail.execution(81L);
            try (AuditTrail server = AuditTrail.open(request,headers::put)) {
                AuditTrail.verifying(() -> { AuditTrail.identity("ADMIN"); return null; });
                AuditTrail.target("t","c","movie");
                AuditTrail.identity("SA:tn-movie");
            }
            AuditTrail.acceptTarget(headers.get(AuditHeaders.TARGET));
            AuditTrail.identity(headers.get(AuditHeaders.IDENTITY));
            PlatformAuditLog record = new PlatformAuditLog();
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
