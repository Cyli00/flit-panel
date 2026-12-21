# 后端测试

容器构建与运行使用 Temurin 25，字节码目标保持 Java 21。进入 `springboot-backend`，运行 `./mvnw test`，单元测试使用临时证书目录，无需配置数据库或启动服务。完整测试环境见 [CI](../.github/workflows/docker-build.yml)。集成测试会清空业务表，只允许使用可销毁的独立 `flit_test` 库，要求 TLS 主机名校验和仅限读写数据的账号。设置 `FLIT_AGENT_BIN` 后会启动真实的旧版和新版 Agent 进程。

开发用的 `com.admin.CodeGenerator` 在测试源码里，使用 test 类路径运行，工作目录下生成 `src/main`。参数为表名，多个表名以英文逗号分隔，不传参数可从终端输入。仅连接开发库，使用 `DB_HOST`、`DB_NAME`、`DB_USER`、`DB_PASSWORD` 和 `/app/db-tls/ca.p12`。

# 升级与回滚

1. 在 5.7 完成备份并验证恢复。使用数据库管理账号按顺序执行 `doc/migrations` 中 001、002、003，部署仍支持 5.7 的安全版本。重跑索引脚本按索引名跳过已存在的项，需要另行核对列定义。
2. 如果有旧 Agent，在受控网络设置 `LEGACY_BIND`、原 `BACKEND_PORT` 和 `AGENT_LEGACY_UNTIL`。截止时间使用 UTC 的 ISO 8601 格式，最长 30 天。逐台迁移并验证原端口后清空旧入口设置。凭据切换后不会自动退回旧协议。安装意外中止可用 `bash /etc/gost/flit-install.sh --recover` 复核。
3. 订阅客户端在个人菜单生成流量订阅凭据，使用 HTTPS 和 Authorization 请求头。旧查询需单独设置 `SUBSCRIPTION_LEGACY_UNTIL`，最长 30 天。首次生成后该账号永久停用旧查询，需更换可能泄露的登录密码。
4. 单独安排数据库窗口。预先进行版本兼容检查和完整恢复演练。正式导出前停止新业务写入并排空上报，停止面板写入后用 `bash panel_install.sh --backup` 备份。用 `bash mysql_upgrade.sh 备份.sql` 在 amd64 主机按 5.7、8.0、8.4 顺序验证标准库，留足磁盘空间。恢复包包含敏感数据。
5. 在原部署目录用 8.4 版本的 `bash panel_install.sh --stage-mysql84 恢复包目录` 生成 `mysql84-deploy`。核对配置、原节点 CA 和数据卷。保留新目录生成的 `COMPOSE_PROJECT_NAME`，避免用 `-p` 或终端变量覆盖。新旧容器、日志与网络独立，运维用 `docker compose exec 服务名`，不依赖固定容器名。两套服务共用节点 CA 和对外端口，不能同时运行。旧服务停止并保留原卷后，在新目录先执行 `docker compose up -d --wait mysql`。核对 `84.stats`、账号和权限后才启动其余服务。禁止将 5.7 卷挂给 8.4。恢复写入前可停止新服务并使用旧目录和原卷回退，已有新写入时先对账并回放增量。
6. 数据库证书有效期两年，剩余 60 天内可用 `bash panel_install.sh --renew-db-tls` 续签，并在 MySQL 中执行 `ALTER INSTANCE RELOAD TLS`。保留原 CA。完成数据库观察后再单独升级 Spring Boot。
7. 单独切换到 Spring Boot 3.5.16，数据库和证书保持不变。检查登录、验证码、管理 WebSocket、流量上报、两端隧道和异常响应。回退时用同一数据库版本和同一节点 CA 的前一版镜像。
8. 在 Spring Boot 3.5.16 上单独将运行环境切换到 Java 25。验证容器健康检查和日志后，再单独升级至 Spring Boot 4.2.1。复测第 7 步，特别核对 Jackson 3 下验证码、订阅、安装命令的响应内容和状态码。

## 多跳与 Padding-TLS

在启动包含多跳功能的面板前停写、备份，在已验证的目标库按顺序执行到 `004_relay_paths.sql` 和 `005_padding.sql`。如果第 5 步直接使用新版面板，在只启动 MySQL 并核对恢复数据后执行。新建空库由同版本 `gost.sql` 初始化。004 回填入口、出口和旧节点范围。出现端口重复或孤立节点时先核对原记录，不要忽略错误继续部署。

原隧道保持原协议。新建隧道选择双向验证，再选择编排，按需增加入口、中转组和出口。每个节点为每条转发分配一个端口，手填端口只指定主入口。入口放通 TCP 和 UDP，下游只需对上一跳放通 TCP。各入口分别限速、合并计费。主备切换仅对新连接生效。

在隧道页创建 Padding 策略，在目标跳的“从上一跳接入”中选择。相邻两组必须全部使用支持 ptls 的 Agent。链路仍需 mTLS。自定义文本使用 LF，单规则最多 128 项，分片上限之和最多 65535。选择立即轮换后刷新查看待确认数量，离线节点重新接入时补发。轮换保留存量连接，配置 ptls 监听的节点收到 SIGHUP 时只重读 gost.json 中的监听策略。

变更路径请并行新建链路，验证新端口再切流。旧版面板不能管理新链路。回退前先通过新版面板移除新增的转发和链路，停写并核对回退点之后的数据，使用匹配的备份和节点配置。

## 密码哈希（password-hash-upgrade / PASSWORD_HASH_UPGRADE）

- `true`（默认）：新密码和改密写入新格式（HMAC-SHA256 预哈希 + BCrypt），旧 MD5 用户登录成功后自动迁移。
  **迁移过的账号回滚到 1.4.3 后无法登录**，因为 1.4.3 只认 MD5。
- `false`（兼容模式）：仍按 MD5 保存、登录不迁移，已经迁移过的账号照样能登录。想保留回滚余地时，
  可以先用 `false` 部署观察，确认不回滚后再改成 `true` 并重启。

旧版 1.4.3 不识别已迁移的密码。回退需选择支持当前密码格式的应用版本，避免统一重置账号密码。

## 其他配置

- `JWT_EXPIRE_DAYS` 默认 7 天，两份 Compose 均已传入。
- `ws-token-recheck-ms` 控制有消息时的令牌复查间隔，默认 30000 毫秒。`ws-session-sweep-ms` 独立控制空闲连接的定期复查，默认同为 30000 毫秒。
