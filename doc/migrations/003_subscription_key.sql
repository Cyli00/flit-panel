CREATE TABLE IF NOT EXISTS `subscription_key` (
  `user_id` int NOT NULL,
  `revision` bigint NOT NULL,
  `digest` binary(32) DEFAULT NULL,
  `password_version` char(16) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL,
  PRIMARY KEY (`user_id`),
  CONSTRAINT `fk_subscription_key_user` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
