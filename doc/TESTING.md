# 后端测试

单元测试不需要外部依赖。集成测试 `PanelIT` 会启动完整的 Spring Boot 面板，连一个真实 MySQL，
再用进程内的假 gost 节点（`FakeGostNode`，通过 `/system-info` WebSocket 接入）记录面板下发的命令。
假节点默认对所有命令回复 OK，也可以让某条命令的回复延迟（模拟网络延迟）或让某类命令失败。
不连接任何真实节点或服务器。

```bash
# 1. 起一个临时 MySQL 并导入表结构（生产用 5.7，8.0 也测过）
docker run -d --name flit-mysql -e MYSQL_ROOT_PASSWORD=testroot -e MYSQL_DATABASE=gost \
  -e MYSQL_USER=gost -e MYSQL_PASSWORD=gosttest -p 13306:3306 mysql:5.7.44 --character-set-server=utf8mb4
sleep 25
docker exec -i flit-mysql mysql -ugost -pgosttest gost < gost.sql
# 并发登录的两项测试要读 information_schema.processlist 里其他连接的语句
docker exec flit-mysql mysql -uroot -ptestroot -e "GRANT PROCESS ON *.* TO 'gost'@'%'"

# 2. 跑测试（没设置 FLIT_IT_DB_URL 时 PanelIT 自动跳过）
cd springboot-backend
export FLIT_IT_DB_URL='jdbc:mysql://127.0.0.1:13306/gost?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai'
export FLIT_IT_DB_USER=gost FLIT_IT_DB_PASSWORD=gosttest
mvn test -Dtest='PanelIT,LogAspectMaskTest,PasswordUtilTest'
```

注意：`PanelIT` 会清空业务表（保留 id=1 的管理员），只能对测试库运行。
仓库原有的 `AdminApplicationTests` 需要 `JWT_SECRET`、`DB_HOST` 等环境变量，没有它们时会失败，与本测试无关。

# 升级与回滚

## 数据库索引

已有部署执行 `doc/migrations/001_add_indexes.sql`。脚本可以重复执行，中途失败后再跑一次只会补上缺的索引。

## 密码哈希（password-hash-upgrade / PASSWORD_HASH_UPGRADE）

- `true`（默认）：新密码和改密写入新格式（HMAC-SHA256 预哈希 + BCrypt），旧 MD5 用户登录成功后自动迁移。
  **迁移过的账号回滚到 1.4.3 后无法登录**，因为 1.4.3 只认 MD5。
- `false`（兼容模式）：仍按 MD5 保存、登录不迁移，已经迁移过的账号照样能登录。想保留回滚余地时，
  可以先用 `false` 部署观察，确认不回滚后再改成 `true` 并重启。

已经迁移后又必须回滚到 1.4.3 时，在回滚前用 SQL 把受影响账号重置为一个临时密码的 MD5，再让用户登录后修改：

```sql
-- 例：把 admin_user 临时重置为 TempPass-123（MD5 = md5('TempPass-123')）
UPDATE `user` SET pwd = MD5('TempPass-123') WHERE `user` = 'admin_user';
-- 查看还有哪些账号是新格式
SELECT id, `user` FROM `user` WHERE pwd LIKE '$fp-hs256-bcrypt$%';
```

## 其他配置

- `JWT_EXPIRE_DAYS`：token 有效期（天），默认 7。两份 docker-compose 已传入。
- `ws-token-recheck-ms`：管理端 WebSocket 连接复查 token 的间隔，默认 30000；用户被停用或改密后最迟这么久断开。
