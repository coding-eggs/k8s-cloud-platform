package com.coding.common.audit;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AuditActionTest {

    @Test
    void auditFilterIncludesCredentialActionsInSortedOrder() {
        assertThat(AuditAction.all()).isSorted().contains(
                "credential:create", "credential:update", "credential:delete", "credential:test");
    }
}
