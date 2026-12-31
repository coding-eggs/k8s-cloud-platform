-- 仅供旧库清理已下线的 GPU 准入权限。已在平台权限点页面软删除这两行时，无需再手动执行。
-- 按原始种子和路径精确匹配，保留同权限码下的配额查询、配置及其他接口。
UPDATE platform_permission
SET deleted_at = CURRENT_TIMESTAMP
WHERE deleted_at IS NULL
  AND domain COLLATE utf8mb4_0900_bin = 'API'
  AND service COLLATE utf8mb4_0900_bin = 'platform-api'
  AND action COLLATE utf8mb4_0900_bin = 'POST'
  AND code COLLATE utf8mb4_0900_bin = 'platform:cluster:manage'
  AND (id COLLATE utf8mb4_0900_bin, resource COLLATE utf8mb4_0900_bin) IN (
      ('perm_gpu_quota_enable', '/cluster/gpu-quotas/enable-admission'),
      ('perm_gpu_quota_disable', '/cluster/gpu-quotas/disable-admission')
  );
