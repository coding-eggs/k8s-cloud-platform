ALTER TABLE platform_app_dependency
    ADD COLUMN init_attempt_id CHAR(36) DEFAULT NULL COMMENT '当前初始化任务的领取令牌';
