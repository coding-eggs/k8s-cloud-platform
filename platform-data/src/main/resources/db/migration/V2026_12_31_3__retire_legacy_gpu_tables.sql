-- 仅供已切换到 DRA 和原生配额的旧库升级。确认旧准入服务停用并备份这四张表后单独执行。
-- 先删除引用 quota_scope 的预占表。保留 GPU 验证记录和命名空间 GPU 申请数据。
DROP TABLE IF EXISTS platform_gpu_pod_claim;
DROP TABLE IF EXISTS platform_gpu_quota_scope;
DROP TABLE IF EXISTS platform_gpu_quota_policy;
DROP TABLE IF EXISTS platform_gpu_admission_member;
