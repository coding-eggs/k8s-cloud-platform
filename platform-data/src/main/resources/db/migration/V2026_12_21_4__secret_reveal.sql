-- 独立授权，默认不授予任何角色。
INSERT INTO platform_permission(id,domain,service,resource,action,code,description) VALUES
 ('perm_res_sec_reveal','API','platform-api','/secrets/{name}/reveal','POST','tenant:secret:reveal','查看业务 Secret 原值')
ON DUPLICATE KEY UPDATE code=VALUES(code),description=VALUES(description);
