ALTER TABLE platform_application
  ADD COLUMN active_slug varchar(64) GENERATED ALWAYS AS (if(deleted_at is null,slug,NULL)) STORED,
  ADD UNIQUE KEY uk_app_active_slug (cluster_id,`namespace`,active_slug);

CREATE TABLE `platform_app_copy` (
  `target_app_id` varchar(64) NOT NULL,
  `source_app_id` varchar(64) NOT NULL,
  `source_release_no` int NOT NULL,
  `request_id` varchar(64) NOT NULL,
  `pending_json` mediumtext NOT NULL COMMENT '目标草稿的待绑定资源及核对项',
  PRIMARY KEY (`target_app_id`),
  UNIQUE KEY `uk_app_copy_request` (`source_app_id`,`request_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='应用复制来源及目标草稿待办';

INSERT INTO platform_permission (id,domain,service,resource,action,code,description) VALUES
  ('perm_app_copy_create', 'API', 'platform-api', '/application/copy/create', 'POST', 'tenant:application:write', '复制线上应用为目标草稿'),
  ('perm_app_copy_status', 'API', 'platform-api', '/application/copy/status', 'POST', 'tenant:application:read', '读取复制来源和目标配置待办'),
  ('perm_app_copy_bind', 'API', 'platform-api', '/application/copy/bind', 'POST', 'tenant:application:write', '绑定复制草稿的目标环境资源');

INSERT INTO platform_role_permission (id,role_id,permission_id) VALUES
  ('rp_admin_app_copy_create', 'builtin_role_admin', 'perm_app_copy_create'),
  ('rp_tenant_admin_app_copy_create', 'builtin_role_tenant_admin', 'perm_app_copy_create'),
  ('rp_admin_app_copy_status', 'builtin_role_admin', 'perm_app_copy_status'),
  ('rp_tenant_admin_app_copy_status', 'builtin_role_tenant_admin', 'perm_app_copy_status'),
  ('rp_tenant_member_app_copy_status', 'builtin_role_tenant_member', 'perm_app_copy_status'),
  ('rp_admin_app_copy_bind', 'builtin_role_admin', 'perm_app_copy_bind'),
  ('rp_tenant_admin_app_copy_bind', 'builtin_role_tenant_admin', 'perm_app_copy_bind');
