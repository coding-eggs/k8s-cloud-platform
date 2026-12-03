ALTER TABLE platform_app_release
    ADD COLUMN source_app_id VARCHAR(64) DEFAULT NULL COMMENT '晋级来源应用' AFTER source_release_no,
    ADD COLUMN promotion_key CHAR(64) DEFAULT NULL COMMENT '晋级请求去重键' AFTER source_app_id,
    ADD COLUMN promotion_services TEXT DEFAULT NULL COMMENT '本次晋级的服务 key 列表' AFTER promotion_key,
    ADD UNIQUE KEY uk_app_promotion (app_id, promotion_key);

INSERT INTO platform_permission (id,domain,service,resource,action,code,description) VALUES
    ('perm_app_promotion_options','API','platform-api','/application/promotion/options','POST','tenant:application:read','晋级目标和来源镜像'),
    ('perm_app_promotion_preview','API','platform-api','/application/promotion/preview','POST','tenant:application:read','预览环境晋级'),
    ('perm_app_promotion_create','API','platform-api','/application/promotion/create','POST','tenant:application:write','创建环境晋级发布');

INSERT INTO platform_role_permission (id,role_id,permission_id) VALUES
    ('rp_admin_app_promotion_options','builtin_role_admin','perm_app_promotion_options'),
    ('rp_admin_app_promotion_preview','builtin_role_admin','perm_app_promotion_preview'),
    ('rp_admin_app_promotion_create','builtin_role_admin','perm_app_promotion_create'),
    ('rp_tenant_admin_app_promotion_options','builtin_role_tenant_admin','perm_app_promotion_options'),
    ('rp_tenant_admin_app_promotion_preview','builtin_role_tenant_admin','perm_app_promotion_preview'),
    ('rp_tenant_admin_app_promotion_create','builtin_role_tenant_admin','perm_app_promotion_create'),
    ('rp_tenant_member_app_promotion_options','builtin_role_tenant_member','perm_app_promotion_options'),
    ('rp_tenant_member_app_promotion_preview','builtin_role_tenant_member','perm_app_promotion_preview');
