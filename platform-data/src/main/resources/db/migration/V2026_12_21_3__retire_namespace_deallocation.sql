-- 移除旧解绑接口的权限映射。保留分配、回收、销毁权限和历史审计记录，不修改任何命名空间。
DELETE rp FROM platform_role_permission rp
JOIN platform_permission p ON p.id = rp.permission_id
WHERE p.service = 'platform-api' AND p.domain = 'API'
  AND p.resource = '/tenant/namespace/deallocate' AND p.action = 'POST';

DELETE FROM platform_permission
WHERE service = 'platform-api' AND domain = 'API'
  AND resource = '/tenant/namespace/deallocate' AND action = 'POST';
