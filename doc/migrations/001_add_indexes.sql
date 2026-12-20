-- 已有部署的增量索引（新装的 gost.sql 已包含）。
-- 只加普通二级索引，不改数据、不加唯一约束；执行前建议先备份数据库。
-- 可重复执行：每个索引先查 information_schema.statistics，已存在就跳过，
-- 中途失败后重新执行只会补上缺的那几个。兼容 MySQL 5.7 和 8.0，不需要建存储过程的权限。
-- 用法示例：docker exec -i gost-mysql mysql -u<用户> -p<密码> <库名> < 001_add_indexes.sql

SET @ddl = IF((SELECT COUNT(*) FROM information_schema.statistics
               WHERE table_schema = DATABASE() AND table_name = 'node' AND index_name = 'idx_node_secret') = 0,
              'ALTER TABLE `node` ADD KEY `idx_node_secret` (`secret`)',
              'SELECT ''idx_node_secret 已存在，跳过'' AS msg');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @ddl = IF((SELECT COUNT(*) FROM information_schema.statistics
               WHERE table_schema = DATABASE() AND table_name = 'forward' AND index_name = 'idx_forward_user_tunnel') = 0,
              'ALTER TABLE `forward` ADD KEY `idx_forward_user_tunnel` (`user_id`, `tunnel_id`)',
              'SELECT ''idx_forward_user_tunnel 已存在，跳过'' AS msg');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @ddl = IF((SELECT COUNT(*) FROM information_schema.statistics
               WHERE table_schema = DATABASE() AND table_name = 'forward' AND index_name = 'idx_forward_tunnel') = 0,
              'ALTER TABLE `forward` ADD KEY `idx_forward_tunnel` (`tunnel_id`)',
              'SELECT ''idx_forward_tunnel 已存在，跳过'' AS msg');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @ddl = IF((SELECT COUNT(*) FROM information_schema.statistics
               WHERE table_schema = DATABASE() AND table_name = 'user' AND index_name = 'idx_user_user') = 0,
              'ALTER TABLE `user` ADD KEY `idx_user_user` (`user`)',
              'SELECT ''idx_user_user 已存在，跳过'' AS msg');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @ddl = IF((SELECT COUNT(*) FROM information_schema.statistics
               WHERE table_schema = DATABASE() AND table_name = 'user_tunnel' AND index_name = 'idx_ut_user_tunnel') = 0,
              'ALTER TABLE `user_tunnel` ADD KEY `idx_ut_user_tunnel` (`user_id`, `tunnel_id`)',
              'SELECT ''idx_ut_user_tunnel 已存在，跳过'' AS msg');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @ddl = IF((SELECT COUNT(*) FROM information_schema.statistics
               WHERE table_schema = DATABASE() AND table_name = 'statistics_flow' AND index_name = 'idx_sf_user_time') = 0,
              'ALTER TABLE `statistics_flow` ADD KEY `idx_sf_user_time` (`user_id`, `created_time`)',
              'SELECT ''idx_sf_user_time 已存在，跳过'' AS msg');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
