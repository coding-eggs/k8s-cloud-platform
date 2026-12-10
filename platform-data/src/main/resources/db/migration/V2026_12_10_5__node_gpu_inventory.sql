INSERT INTO platform_permission (id,domain,service,resource,action,code,description) VALUES
  ('perm_node_gpu_inventory', 'API', 'platform-api', '/nodes/gpu-inventory', 'POST', 'platform:cluster:manage', '读取节点和集群 GPU 规格目录');

INSERT INTO platform_role_permission (id,role_id,permission_id)
SELECT REPLACE(UUID(),'-',''),role_id,'perm_node_gpu_inventory' FROM platform_role_permission
WHERE permission_id='perm_res_node_list';
