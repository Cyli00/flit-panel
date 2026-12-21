SET @ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='node' AND column_name='port_range'), 'SELECT 1', 'ALTER TABLE node ADD COLUMN port_range varchar(1024) DEFAULT NULL');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
SET @ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='flow_receipt' AND column_name='transport' AND character_maximum_length<16), 'ALTER TABLE flow_receipt MODIFY transport varchar(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL', 'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
CREATE TABLE IF NOT EXISTS chain_tunnel (
  tunnel_id int NOT NULL,
  inx int NOT NULL,
  position_in_group int NOT NULL,
  chain_type tinyint NOT NULL,
  node_id int NOT NULL,
  strategy varchar(16) NOT NULL,
  protocol varchar(16) NOT NULL,
  padding_config_id bigint DEFAULT NULL,
  PRIMARY KEY(tunnel_id,inx,position_in_group),
  KEY idx_chain_node(node_id),
  KEY idx_chain_padding(padding_config_id),
  FOREIGN KEY(tunnel_id) REFERENCES tunnel(id) ON DELETE CASCADE,
  FOREIGN KEY(node_id) REFERENCES node(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS forward_port (
  forward_id int NOT NULL,
  node_id int NOT NULL,
  port int NOT NULL,
  PRIMARY KEY(node_id,port),
  KEY idx_forward_port(forward_id),
  FOREIGN KEY(forward_id) REFERENCES `forward`(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

START TRANSACTION;
UPDATE node SET port_range=CONCAT(port_sta,'-',port_end) WHERE port_range IS NULL;
INSERT INTO chain_tunnel(tunnel_id,inx,position_in_group,chain_type,node_id,strategy,protocol)
SELECT t.id,0,0,1,t.in_node_id,'fifo','tcp' FROM tunnel t
WHERE t.protocol <> 'flit-path' AND NOT EXISTS (SELECT 1 FROM chain_tunnel c WHERE c.tunnel_id=t.id AND c.inx=0);
INSERT INTO chain_tunnel(tunnel_id,inx,position_in_group,chain_type,node_id,strategy,protocol)
SELECT t.id,1,0,3,t.out_node_id,'fifo',t.protocol FROM tunnel t
WHERE t.type=2 AND t.protocol <> 'flit-path' AND NOT EXISTS (SELECT 1 FROM chain_tunnel c WHERE c.tunnel_id=t.id AND c.inx=1);
INSERT INTO forward_port(forward_id,node_id,port)
SELECT f.id,t.in_node_id,f.in_port FROM `forward` f JOIN tunnel t ON t.id=f.tunnel_id
WHERE t.protocol <> 'flit-path' AND NOT EXISTS (SELECT 1 FROM forward_port p WHERE p.node_id=t.in_node_id AND p.port=f.in_port AND p.forward_id=f.id);
INSERT INTO forward_port(forward_id,node_id,port)
SELECT f.id,t.out_node_id,f.out_port FROM `forward` f JOIN tunnel t ON t.id=f.tunnel_id
WHERE t.type=2 AND t.protocol <> 'flit-path' AND f.out_port IS NOT NULL AND NOT EXISTS (SELECT 1 FROM forward_port p WHERE p.node_id=t.out_node_id AND p.port=f.out_port AND p.forward_id=f.id);
COMMIT;
