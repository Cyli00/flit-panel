-- 已有部署的增量索引（新装的 gost.sql 已包含）。
-- 只加普通二级索引，不改数据、不加唯一约束；可在面板运行时执行，执行前建议先备份数据库。
-- 用法示例：docker exec -i gost-mysql mysql -u<用户> -p<密码> <库名> < 001_add_indexes.sql
ALTER TABLE `node`            ADD KEY `idx_node_secret` (`secret`);
ALTER TABLE `forward`         ADD KEY `idx_forward_user_tunnel` (`user_id`, `tunnel_id`),
                              ADD KEY `idx_forward_tunnel` (`tunnel_id`);
ALTER TABLE `user`            ADD KEY `idx_user_user` (`user`);
ALTER TABLE `user_tunnel`     ADD KEY `idx_ut_user_tunnel` (`user_id`, `tunnel_id`);
ALTER TABLE `statistics_flow` ADD KEY `idx_sf_user_time` (`user_id`, `created_time`);
