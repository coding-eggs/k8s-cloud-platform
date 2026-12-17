ALTER TABLE platform_gpu_admission_member
  ADD COLUMN `policy_checked_at` datetime(3) DEFAULT NULL COMMENT '当前入口共享策略最近核验时间',
  ADD COLUMN `revoking` tinyint(1) NOT NULL DEFAULT 0 COMMENT '来源撤销中，禁止重新加入共享白名单';
