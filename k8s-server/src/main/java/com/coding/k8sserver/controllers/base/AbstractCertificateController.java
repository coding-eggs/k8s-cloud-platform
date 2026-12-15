package com.coding.k8sserver.controllers.base;

import com.coding.common.models.k8s.dto.ManagedTlsCertificate.*;
import com.coding.common.models.system.ResponseData;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.AccessBoundaryAware;
import com.coding.k8sserver.services.CertificateAccess;
import com.coding.k8sserver.services.CertificateManagement;
import com.coding.k8sserver.services.CertificateReferences;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RequiredArgsConstructor
public abstract class AbstractCertificateController implements AccessBoundaryAware {
    protected final CertificateAccess access;
    protected final CertificateManagement management;
    protected final CertificateReferences references;
    private final AccessBoundary boundary;

    @Override public AccessBoundary accessBoundary() { return boundary; }

    private CertificateAccess.Scope scope(Scoped query, boolean write) {
        return access.resolve(query, boundary == AccessBoundary.TENANT, write);
    }

    @PostMapping
    public ResponseData<View> read(@RequestBody Query query) {
        return new ResponseData<>(management.read(scope(query, false)));
    }

    @PostMapping("/usages")
    public ResponseData<java.util.List<Usage>> usages(@RequestBody UsageQuery query) {
        var s = scope(query, false);
        return new ResponseData<>(references.usages(s, access.reader(s), query.name()));
    }

    @PostMapping("/issue")
    public ResponseData<Status> issue(@RequestBody Issue request) {
        return new ResponseData<>(management.issue(scope(request, true), request, false));
    }

    @PostMapping("/update")
    public ResponseData<Status> update(@RequestBody Issue request) {
        return new ResponseData<>(management.issue(scope(request, true), request, true));
    }

    @PostMapping("/renew")
    public ResponseData<Status> renew(@RequestBody Action action) {
        return new ResponseData<>(management.renew(scope(action, true), action));
    }

    @PostMapping("/delete")
    public ResponseData<Void> delete(@RequestBody Action action) {
        management.delete(scope(action, true), action);
        return new ResponseData<>();
    }
}
