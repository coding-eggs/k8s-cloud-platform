INSERT INTO platform_permission (id,domain,service,resource,action,code,description) VALUES
  ('perm_node_drain_preview','API','platform-api','/nodes/drain-preview','POST','platform:cluster:manage','节点驱逐影响预览');

INSERT INTO platform_role_permission (id,role_id,permission_id)
SELECT REPLACE(UUID(),'-',''),role_id,'perm_node_drain_preview' FROM platform_role_permission
WHERE permission_id='perm_res_node_drain';
