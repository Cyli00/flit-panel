CREATE TABLE IF NOT EXISTS padding_scheme_config (
  id bigint NOT NULL AUTO_INCREMENT,
  name varchar(100) NOT NULL,
  mode varchar(16) NOT NULL,
  rotate_interval_min int NOT NULL,
  active_scheme text NOT NULL,
  active_md5 char(32) NOT NULL,
  pool_json mediumtext NOT NULL,
  pool_index int NOT NULL,
  updated_time bigint NOT NULL,
  PRIMARY KEY(id),
  UNIQUE KEY uk_padding_name(name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='forward_port' AND column_name='padding_md5'), 'SELECT 1', 'ALTER TABLE forward_port ADD COLUMN padding_md5 char(32) DEFAULT NULL');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
SET @ddl = IF(EXISTS(SELECT 1 FROM information_schema.table_constraints WHERE constraint_schema=DATABASE() AND table_name='chain_tunnel' AND constraint_name='fk_path_padding'), 'SELECT 1', 'ALTER TABLE chain_tunnel ADD CONSTRAINT fk_path_padding FOREIGN KEY(padding_config_id) REFERENCES padding_scheme_config(id)');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
