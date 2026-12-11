ALTER TABLE platform_namespace_request ADD COLUMN gpu_items_json TEXT, ADD COLUMN gpu_namespace_uid VARCHAR(64);

INSERT INTO platform_permission(id,domain,service,resource,action,code,description)
VALUES ('perm_ns_req_gpu','API','platform-api','/namespace-requests/gpu-options','POST','tenant:namespace:request','查看可申请的 GPU 规格及本空间额度'),
       ('perm_ns_review_gpu','API','platform-api','/namespace-requests/review-gpu','POST','platform:namespace:review','审批时核对 GPU 规格和额度')
ON DUPLICATE KEY UPDATE code=VALUES(code),description=VALUES(description);

INSERT IGNORE INTO platform_role_permission(id,role_id,permission_id)
SELECT CONCAT('rn_', MD5(CONCAT(rp.role_id, dest.id))),rp.role_id,dest.id
FROM platform_role_permission rp
JOIN platform_permission src ON src.id=rp.permission_id
JOIN platform_permission dest ON dest.service=src.service AND dest.action=src.action
    AND ((src.resource='/namespace-requests/submit' AND dest.resource='/namespace-requests/gpu-options')
      OR (src.resource='/namespace-requests/review' AND dest.resource='/namespace-requests/review-gpu'))
WHERE src.service='platform-api' AND src.action='POST';
