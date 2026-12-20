-- 轻语 1.4.0
-- 此入口已停用，防止旧的拼接脚本绕过校验，留下未登记版本的半成品库。
-- 创建新库：java -jar target/java-socket-chat-jar-with-dependencies.jar --init-db
-- 已有库：完成停写和可恢复备份后执行 --migrate，再执行 --verify-db。
-- 迁移文件在 db/migration/，由 SchemaMigrator 按版本顺序处理。请勿手动拼接。
-- 下列语句只返回明确的失败，不选择、不创建、不修改任何业务库。
SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'schema.sql retired. Use the 1.4.0 JAR --init-db or --migrate, then --verify-db.';
