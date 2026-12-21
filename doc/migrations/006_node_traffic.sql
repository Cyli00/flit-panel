CREATE TABLE IF NOT EXISTS node_traffic (
  node_id int NOT NULL,
  reset_day tinyint unsigned NOT NULL DEFAULT 1,
  next_reset bigint NOT NULL,
  uploaded bigint NOT NULL DEFAULT 0,
  downloaded bigint NOT NULL DEFAULT 0,
  last_sent bigint DEFAULT NULL,
  last_received bigint DEFAULT NULL,
  last_uptime bigint DEFAULT NULL,
  sampled_at bigint DEFAULT NULL,
  PRIMARY KEY (node_id),
  CONSTRAINT fk_node_traffic FOREIGN KEY (node_id) REFERENCES node(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
