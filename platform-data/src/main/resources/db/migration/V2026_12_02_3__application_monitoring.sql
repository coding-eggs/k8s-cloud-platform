INSERT INTO platform_permission (id,domain,service,resource,action,code,description) VALUES
  ('perm_app_monitor', 'API', 'platform-api', '/application/monitor', 'POST', 'tenant:application:read', '应用监控');
INSERT INTO platform_role_permission (id,role_id,permission_id) VALUES
  ('rp_admin_app_monitor', 'builtin_role_admin', 'perm_app_monitor'),
  ('rp_tenant_admin_app_monitor', 'builtin_role_tenant_admin', 'perm_app_monitor'),
  ('rp_tenant_member_app_monitor', 'builtin_role_tenant_member', 'perm_app_monitor');
