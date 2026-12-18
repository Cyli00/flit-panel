# 后端测试

单元测试不需要外部依赖。集成测试 `PanelIT` 会启动完整的 Spring Boot 面板，连一个真实 MySQL，
再用进程内的假 gost 节点（`FakeGostNode`，通过 `/system-info` WebSocket 接入、对所有命令回复 OK）
记录面板下发的命令。不连接任何真实节点或服务器。

```bash
# 1. 起一个临时 MySQL 并导入表结构
docker run -d --name flit-mysql -e MYSQL_ROOT_PASSWORD=testroot -e MYSQL_DATABASE=gost \
  -e MYSQL_USER=gost -e MYSQL_PASSWORD=gosttest -p 13306:3306 mysql:8.0 --character-set-server=utf8mb4
sleep 25
docker exec -i flit-mysql mysql -ugost -pgosttest gost < gost.sql

# 2. 跑测试（没设置 FLIT_IT_DB_URL 时 PanelIT 自动跳过）
cd springboot-backend
export FLIT_IT_DB_URL='jdbc:mysql://127.0.0.1:13306/gost?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai'
export FLIT_IT_DB_USER=gost FLIT_IT_DB_PASSWORD=gosttest
mvn test -Dtest='PanelIT,LogAspectMaskTest,PasswordUtilTest'
```

注意：`PanelIT` 会清空业务表（保留 id=1 的管理员），只能对测试库运行。
仓库原有的 `AdminApplicationTests` 需要 `JWT_SECRET`、`DB_HOST` 等环境变量，没有它们时会失败，与本测试无关。
