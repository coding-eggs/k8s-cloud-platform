-- MySQL 8。保留历史说明，允许同一次发布保存多个 Git 提交正文及补充说明。
SET @release_note_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'platform_app_release'
      AND COLUMN_NAME = 'note' AND DATA_TYPE IN ('varchar', 'tinytext', 'text')
), 'ALTER TABLE platform_app_release MODIFY COLUMN note MEDIUMTEXT NULL COMMENT ''发布说明（归档的 Git 提交信息及用户补充说明）''', 'SELECT 1');
PREPARE release_note_stmt FROM @release_note_ddl;
EXECUTE release_note_stmt;
DEALLOCATE PREPARE release_note_stmt;
