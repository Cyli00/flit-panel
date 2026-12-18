CREATE TABLE IF NOT EXISTS `flow_receipt` (
  `forward_id` int NOT NULL,
  `transport` char(3) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `batch` char(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `input_bytes` bigint NOT NULL,
  `output_bytes` bigint NOT NULL,
  PRIMARY KEY (`forward_id`, `transport`),
  CONSTRAINT `fk_flow_receipt_forward` FOREIGN KEY (`forward_id`) REFERENCES `forward` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
