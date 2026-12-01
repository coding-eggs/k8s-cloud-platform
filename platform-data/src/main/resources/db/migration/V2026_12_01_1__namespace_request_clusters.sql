INSERT INTO platform_permission(id,domain,service,resource,action,code,description)
VALUES ('perm_ns_req_clusters','API','platform-api','/namespace-requests/clusters','POST','tenant:namespace:request','申请命名空间时选择目标集群')
ON DUPLICATE KEY UPDATE code=VALUES(code);

INSERT IGNORE INTO platform_role_permission(id,role_id,permission_id)
SELECT CONCAT('rn_',MD5(CONCAT(rp.role_id,'perm_ns_req_clusters'))),rp.role_id,'perm_ns_req_clusters'
FROM platform_role_permission rp JOIN platform_permission p ON p.id=rp.permission_id
WHERE p.service='platform-api' AND p.resource='/namespace-requests/submit' AND p.action='POST';
