INSERT INTO platform_permission(id,domain,service,resource,action,code,description)
VALUES ('perm_ns_req_usage','API','platform-api','/namespace-requests/usage','POST','tenant:namespace:request','查看本租户扩容空间用量'),
       ('perm_ns_review_usage','API','platform-api','/namespace-requests/review-usage','POST','platform:namespace:review','审批时查看扩容空间用量')
ON DUPLICATE KEY UPDATE code=VALUES(code),description=VALUES(description);

INSERT IGNORE INTO platform_role_permission(id,role_id,permission_id)
SELECT CONCAT('rn_', MD5(CONCAT(rp.role_id, dest.id))),rp.role_id,dest.id
FROM platform_role_permission rp
JOIN platform_permission src ON src.id=rp.permission_id
JOIN platform_permission dest ON dest.service=src.service AND dest.action=src.action
    AND ((src.resource='/namespace-requests/submit' AND dest.resource='/namespace-requests/usage')
      OR (src.resource='/namespace-requests/review' AND dest.resource='/namespace-requests/review-usage'))
WHERE src.service='platform-api' AND src.action='POST';
