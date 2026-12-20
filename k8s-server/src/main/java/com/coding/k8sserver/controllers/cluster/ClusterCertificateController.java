package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.ManagedTlsCertificate.*;
import com.coding.common.models.system.ResponseData;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.controllers.base.AbstractCertificateController;
import com.coding.k8sserver.services.CertificateAccess;
import com.coding.k8sserver.services.CertificateManagement;
import com.coding.k8sserver.services.CertificateReferences;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/components/certificates")
public class ClusterCertificateController extends AbstractCertificateController {
    public ClusterCertificateController(CertificateAccess access, CertificateManagement management,
                                        CertificateReferences references) {
        super(access, management, references, AccessBoundary.PLATFORM);
    }

    @PostMapping("/issuer")
    public ResponseData<Issuer> createIssuer(@RequestBody IssuerSetup setup) {
        return new ResponseData<>(management.createIssuer(access.resolve(setup, false, true), setup));
    }

    @PostMapping("/policy")
    public ResponseData<Void> savePolicy(@RequestBody Policy policy) {
        management.savePolicy(access.resolve(policy, false, true), policy);
        return new ResponseData<>();
    }
}
