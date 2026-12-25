package com.coding.k8sserver.components;

import com.coding.common.audit.AuditHeaders;
import com.coding.common.audit.AuditTrail;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import org.slf4j.MDC;

/** 在执行面请求链中采集审计信息。 */
@Component
public class ExecutionAuditFilter extends OncePerRequestFilter {
    @Override protected void doFilterInternal(HttpServletRequest req, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try (AuditTrail ignored = AuditTrail.open(req.getHeader(AuditHeaders.REQUEST), response::setHeader);
             MDC.MDCCloseable request = MDC.putCloseable("requestId",AuditTrail.requestId())) {
            String id = req.getHeader(AuditHeaders.EXECUTION);
            if (id != null && id.matches("[0-9]{1,18}")) {
                AuditTrail.execution(Long.parseLong(id));
            }
            chain.doFilter(req,response);
        }
    }
}
