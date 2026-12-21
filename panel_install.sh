#!/usr/bin/env bash
set -Eeuo pipefail
umask 077

release=https://github.com/Cyli00/flit-panel/releases/latest/download
stage=
offline=

database_image=mysql:8.4.13.1@sha256:2eefa37102820b382a2655dd5f0d3c237dc9e7101881cf8606f0552b134676ac
trust_tools=eclipse-temurin@sha256:4d4dcd22a86e89648ddee73ca484ae307df38d26c33a7475fe0b0458d2da2c0e

mysql_readable() {
    local file=$1
    chmod 0640 "$file"
    timeout 40 docker run --rm --network none --cap-drop ALL --cap-add CHOWN --security-opt no-new-privileges \
        --entrypoint chgrp -v "$file:/tmp/for-mysql" "$database_image" mysql /tmp/for-mysql
}

sign_mysql() {
    local dir=$1
    printf '%s\n' 'subjectAltName=DNS:mysql' 'extendedKeyUsage=serverAuth' 'keyUsage=digitalSignature,keyEncipherment' \
        'basicConstraints=critical,CA:FALSE' > "$stage/db.ext"
    openssl x509 -req -in "$dir/mysql.csr" -CA "$dir/server/ca.crt" -CAkey "$dir/ca.key" \
        -set_serial "0x$(openssl rand -hex 18)" -sha256 -days 730 -extfile "$stage/db.ext" -out "$stage/server.crt"
    openssl verify -CAfile "$dir/server/ca.crt" -verify_hostname mysql -purpose sslserver "$stage/server.crt"
    chmod 0644 "$stage/server.crt"
    mv -f -- "$stage/server.crt" "$dir/server/server.crt"
}

check_mysql_tls() {
    local dir=$1
    for file in server/ca.crt server/server.key server/server.crt client/ca.p12 app-grants.sh ca.key mysql.csr; do
        [[ -s "$dir/$file" && ! -L "$dir/$file" ]] || fail "数据库 TLS 缺少有效的 $file，请从备份恢复"
    done
    openssl verify -CAfile "$dir/server/ca.crt" -verify_hostname mysql -purpose sslserver "$dir/server/server.crt"
    if ! openssl x509 -checkend 5184000 -noout -in "$dir/server/server.crt" >/dev/null; then
        echo "数据库证书将在 60 天内到期，请运行 --renew-db-tls 并在维护窗口重新加载 MySQL TLS"
    fi
}

make_mysql_tls() {
    local dest=$1 tmp=$stage/new-pki
    if [[ -e "$dest" || -L "$dest" ]]; then
        [[ -d "$dest" && ! -L "$dest" ]] || fail "数据库 TLS 路径已被占用"
        check_mysql_tls "$dest"
        return
    fi
    mkdir -p "$tmp/server" "$tmp/client"
    timeout 15 docker image inspect "$database_image" >/dev/null 2>&1 || timeout 450 docker pull "$database_image" >/dev/null
    timeout 15 docker image inspect "$trust_tools" >/dev/null 2>&1 || timeout 450 docker pull "$trust_tools" >/dev/null
    openssl req -x509 -newkey rsa:3072 -nodes -sha256 -days 3650 -subj '/CN=Flit database CA' \
        -addext 'basicConstraints=critical,CA:TRUE,pathlen:0' -addext 'keyUsage=critical,keyCertSign,cRLSign' \
        -keyout "$tmp/ca.key" -out "$tmp/server/ca.crt" 2>"$stage/keygen.log" || fail "数据库 CA 生成失败"
    openssl req -new -newkey rsa:3072 -nodes -sha256 -subj '/CN=mysql' -keyout "$tmp/server/server.key" \
        -out "$tmp/mysql.csr" 2>>"$stage/keygen.log" || fail "数据库私钥生成失败"
    sign_mysql "$tmp"
    chmod 0755 "$tmp/server" "$tmp/client"
    chmod 0644 "$tmp/server/ca.crt"
    mysql_readable "$tmp/server/server.key"
    timeout 45 docker run --rm --network none --user "$(id -u):$(id -g)" --cap-drop ALL \
        --security-opt no-new-privileges -v "$tmp/client:/trust" -v "$tmp/server/ca.crt:/ca.crt:ro" \
        "$trust_tools" keytool -importcert -noprompt -alias flit-db -file /ca.crt -keystore /trust/ca.p12 \
        -storetype PKCS12 -storepass changeit
    cat > "$tmp/app-grants.sh" <<'GRANTS'
[[ "$MYSQL_USER" =~ ^[a-zA-Z0-9_]{1,32}$ && "$MYSQL_USER" != root && "$MYSQL_DATABASE" =~ ^[a-zA-Z0-9_]{1,64}$ ]] || exit 1
flit_schema_pattern=${MYSQL_DATABASE//_/\\_}
docker_process_sql --database=mysql <<SQL
REVOKE ALL PRIVILEGES, GRANT OPTION FROM '$MYSQL_USER'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON \`$flit_schema_pattern\`.* TO '$MYSQL_USER'@'%';
ALTER USER '$MYSQL_USER'@'%' REQUIRE SSL;
SQL
GRANTS
    chmod 0644 "$tmp/client/ca.p12" "$tmp/app-grants.sh"
    mv -Tn -- "$tmp" "$dest"
    [[ ! -d "$tmp" ]] || fail "数据库 TLS 目录发生冲突"
    echo "数据库 TLS 已生成。请将 .flit-db-tls 安全备份，私钥不能进入代码库"
}

renew_mysql_tls() {
    local dir=$PWD/.flit-db-tls
    [[ -d "$dir" && ! -L "$dir" && -f "$dir/ca.key" && -f "$dir/mysql.csr" ]] || fail "缺少数据库 CA 和原始证书请求"
    if openssl x509 -in "$dir/server/server.crt" -checkend 5184000 -noout >/dev/null; then
        echo "数据库证书有效期超过 60 天，无需续期"
        return
    fi
    openssl x509 -in "$dir/server/ca.crt" -checkend 63072000 -noout || fail "数据库 CA 即将过期，需单独轮换"
    sign_mysql "$dir"
    echo "证书已续期，需在 MySQL 内执行 ALTER INSTANCE RELOAD TLS 或在维护窗口重启数据库"
}

stage_mysql84() {
    local origin=$1 output="$PWD/mysql84-deploy" destination="$stage/deployment"
    [[ -d "$origin" && ! -L "$origin" && -f "$origin/restore.sql" && ! -L "$origin/restore.sql" ]] || fail "需要 mysql_upgrade.sh 生成的恢复包目录"
    [[ -f .env && ! -L .env && -f docker-compose.yml ]] || fail "请在已完成安全升级的面板目录运行"
    [[ ! -e "$output" && ! -L "$output" ]] || fail "mysql84-deploy 已存在，请先检查上次准备的部署"
    [[ -z "${COMPOSE_PROJECT_NAME:-}" && -z "${COMPOSE_FILE:-}" ]] || fail "请先取消终端中的 COMPOSE_PROJECT_NAME 和 COMPOSE_FILE，避免复用旧项目"
    timeout 15 docker volume inspect flit_agent_pki >/dev/null 2>&1 || fail "找不到原 flit_agent_pki 卷，请先恢复节点 CA"
    if timeout 15 docker volume inspect mysql_data_84 >/dev/null 2>&1; then fail "新数据库卷已存在，禁止自动复用"; fi
    local file
    for file in restore.sql source.sha256 57.stats 80.stats 84.stats 57.check 80.check 84.check; do
        [[ -f "$origin/$file" && ! -L "$origin/$file" ]] || fail "恢复包缺少 $file"
        awk -v f="$file" '$2 == f && length($1) == 64 {n++} END {exit n != 1}' "$origin/SHA256SUMS" || fail "校验清单缺少 $file"
    done
    (cd "$origin" && sha256sum --check --status SHA256SUMS && cmp 57.stats 80.stats && cmp 57.stats 84.stats) ||
        fail "恢复包校验失败，不能切换数据库"
    prepare
    mkdir "$destination"
    local project
    project="flit84-$(openssl rand -hex 8)"
    [[ $project =~ ^flit84-[0-9a-f]{16}$ ]] || fail "生成独立项目名失败"
    sed -E '/^[[:space:]]*(export[[:space:]]+)?(COMPOSE_PROJECT_NAME|COMPOSE_FILE|AGENT_PKI_EXTERNAL)[[:space:]]*=/d' .env > "$destination/.env"
    printf '\nCOMPOSE_PROJECT_NAME=%s\nAGENT_PKI_EXTERNAL=true\n' "$project" >> "$destination/.env"
    if ! grep -q '^DB_ROOT_PASSWORD=' "$destination/.env"; then
        printf '\nDB_ROOT_PASSWORD=%s\n' "$(openssl rand -hex 24)" >> "$destination/.env"
    fi
    for key in DB_USER DB_NAME DB_PASSWORD DB_ROOT_PASSWORD JWT_SECRET; do
        grep -Eq "^${key}=.+$" "$destination/.env" || fail "请检查 .env 的 $key"
    done
    cp -- "$origin/restore.sql" "$destination/gost.sql"
    cmp "$origin/restore.sql" "$destination/gost.sql"
    mysql_readable "$destination/gost.sql"
    make_mysql_tls "$destination/.flit-db-tls"
    mv -- "$stage/compose.yml" "$destination/docker-compose.yml"
    (cd "$destination" && compose config --quiet)
    mv -Tn -- "$destination" "$output"
    [[ ! -d "$destination" ]] || fail "部署目录发生冲突"
    echo "已在 mysql84-deploy 生成配置，没有启停原服务。请确保使用了停写、排空后导出的最终备份"
    echo "核对 .env 和原 flit_agent_pki 卷，在原目录停止旧应用和旧库并保留所有数据卷"
    echo "新项目 $project 使用独立容器名和网络。请保留新 .env 的项目名，不要传入旧项目的 -p"
    echo "到新目录执行 docker compose up -d --wait mysql，核对行数、流量及账号，确认已依次执行到 005 迁移后再启动其余服务"
    echo "恢复写入前可以停新库回到旧目录。恢复写入后需先对账和回放增量，不能直接切回"
}

fail() {
    printf '操作中止 · %s\n' "$*" >&2
    exit 1
}

compose() {
    timeout 600 docker compose --project-directory "$PWD" --env-file .env -f docker-compose.yml "$@"
}

fetch() {
    local asset=$1
    if [[ -n "$offline" ]]; then
        cp -- "$offline/$asset" "$stage/$asset"
    else
        curl -fsSL --proto '=https' --proto-redir '=https' --connect-timeout 10 --max-time 120 \
            --retry 2 --retry-max-time 180 "$release/$asset" -o "$stage/$asset"
    fi
    if [[ "$asset" != SHA256SUMS ]]; then
        local expected
        expected=$(awk -v f="$asset" '$2==f {print $1}' "$stage/SHA256SUMS")
        [[ "$expected" =~ ^[a-fA-F0-9]{64}$ ]] || fail "校验清单缺少 $asset"
        (cd "$stage" && printf '%s  %s\n' "$expected" "$asset" | sha256sum --check --status) || fail "$asset 校验失败"
    fi
}

prepare() {
    local stack=docker-compose-v4.yml
    if [[ "${FLIT_IPV6:-}" == true ]] || { [[ -f docker-compose.yml ]] && grep -Eq 'enable_ipv6:[[:space:]]*true' docker-compose.yml; }; then
        stack=docker-compose-v6.yml
    fi
    fetch SHA256SUMS
    fetch "$stack"
    sed -i 's/\r$//' "$stage/$stack"
    mv -- "$stage/$stack" "$stage/compose.yml"
    if grep -q ':dev$' "$stage/compose.yml"; then fail "请选择已发布且包含镜像摘要的版本"; fi
    grep -Eq '^ +FLIT_INSTALL_SHA256: [a-f0-9]{64}$' "$stage/compose.yml" || fail "缺少 Agent 安装脚本摘要"
    grep -Eq 'image: ghcr.io/cyli00/flit-panel/backend@sha256:[a-f0-9]{64}$' "$stage/compose.yml" || fail "后端镜像缺少摘要"
    grep -Eq 'image: ghcr.io/cyli00/flit-panel/frontend@sha256:[a-f0-9]{64}$' "$stage/compose.yml" || fail "前端镜像缺少摘要"
}

validate_and_pull() {
    local envfile=$1
    timeout 30 docker compose --project-directory "$PWD" --env-file "$envfile" -f "$stage/compose.yml" config --quiet
    timeout 600 docker compose --project-directory "$PWD" --env-file "$envfile" -f "$stage/compose.yml" pull
}

ensure_port() {
    if [[ ! "$1" =~ ^[1-9][0-9]{0,4}$ ]] || ((10#$1 > 65535)); then
        fail "端口必须是 1 到 65535 之间的整数"
    fi
}

install_panel() {
    for file in .env docker-compose.yml gost.sql; do
        [[ ! -e "$file" && ! -L "$file" ]] || fail "$file 已存在，请使用更新或恢复原部署"
    done
    if timeout 15 docker volume inspect mysql_data >/dev/null 2>&1 || timeout 15 docker volume inspect mysql_data_84 >/dev/null 2>&1 || timeout 15 docker volume inspect flit_agent_pki >/dev/null 2>&1; then
        fail "发现已有数据库卷或节点 CA 卷，请恢复原部署配置"
    fi
    local frontend agent
    read -rp '面板本机端口 [6366] ' frontend
    read -rp '节点 mTLS 接入端口 [6367] ' agent
    frontend=${frontend:-6366}
    agent=${agent:-6367}
    ensure_port "$frontend"
    ensure_port "$agent"
    [[ "$frontend" != "$agent" && "$frontend" != 6365 && "$agent" != 6365 && "$frontend" != 16365 && "$agent" != 16365 ]] || fail "端口冲突"
    prepare
    fetch gost.sql
    {
        echo "DB_NAME=flit_$(openssl rand -hex 6)"
        echo "DB_USER=app_$(openssl rand -hex 6)"
        echo "DB_PASSWORD=$(openssl rand -hex 24)"
        echo "DB_ROOT_PASSWORD=$(openssl rand -hex 24)"
        echo "JWT_SECRET=$(openssl rand -hex 32)"
        echo "PANEL_BIND=127.0.0.1"
        echo "FRONTEND_PORT=$frontend"
        echo "AGENT_PORT=$agent"
        echo "AGENT_LEGACY_UNTIL="
        echo "LEGACY_BIND=127.0.0.1"
        echo "WS_ALLOWED_ORIGINS="
    } > "$stage/new.env"
    for key in DB_PASSWORD DB_ROOT_PASSWORD JWT_SECRET; do grep -Eq "^$key=[a-f0-9]{48,64}$" "$stage/new.env" || fail "生成凭据失败"; done
    validate_and_pull "$stage/new.env"
    make_mysql_tls "$PWD/.flit-db-tls"
    mysql_readable "$stage/gost.sql"
    mv -- "$stage/new.env" .env
    mv -- "$stage/gost.sql" gost.sql
    mv -- "$stage/compose.yml" docker-compose.yml
    compose up -d --wait --wait-timeout 180
    echo "面板监听 127.0.0.1:$frontend。请使用 SSH 本地转发或配置 HTTPS 反向代理，在 .env 中设置可信 WS_ALLOWED_ORIGINS"
    echo "首次登录 admin_user / admin_user，请立即改密。网站配置中的节点接入地址填写节点可达的主机和端口 $agent"
    echo "请安全备份节点 CA 卷 flit_agent_pki、.flit-db-tls、.env 和数据库"
}

backup() {
    local name
    name="database_backup_$(date -u +%Y%m%d_%H%M%S).sql"
    [[ ! -e "$name" ]] || fail "同名备份已存在"
    compose exec -T mysql sh -ec 'export MYSQL_PWD="$MYSQL_ROOT_PASSWORD"; exec mysqldump --protocol=SOCKET --single-transaction --set-gtid-purged=OFF --no-tablespaces --triggers --routines --events --hex-blob --default-character-set=utf8mb4 -uroot "$MYSQL_DATABASE"' > "$stage/backup.sql"
    grep -q 'CREATE TABLE' "$stage/backup.sql" || fail "导出结果没有表结构"
    mv -- "$stage/backup.sql" "$name"
    echo "已导出 $name。另请备份 .env、.flit-db-tls 和 flit_agent_pki 卷，SQL 不包含 CA"
}

update_panel() {
    [[ -f docker-compose.yml && -f .env && -f gost.sql ]] || fail "请在原部署目录运行"
    local version
    version=$(compose exec -T mysql sh -ec 'export MYSQL_PWD="$MYSQL_ROOT_PASSWORD"; exec mysql --protocol=SOCKET -NB -uroot "$MYSQL_DATABASE" -e "SELECT VERSION()"')
    [[ $version == 8.4.* ]] || fail "跨版本更新已拦截。请先停写备份，运行 mysql_upgrade.sh，再用 --stage-mysql84 准备独立目录"
    grep -q 'mysql_data_84:/var/lib/mysql' docker-compose.yml || fail "当前配置未使用独立的 MySQL 8.4 卷"
    check_mysql_tls "$PWD/.flit-db-tls"
    if ! grep -Eq 'springboot-backend:1\.4\.3|ghcr.io/cyli00/flit-panel/backend@sha256:' docker-compose.yml; then
        fail "仅支持从 1.4.3 或本仓库已发布版本更新。更早版本需先在隔离副本升级到 1.4.3"
    fi
    compose exec -T mysql sh -ec 'export MYSQL_PWD="$MYSQL_ROOT_PASSWORD"; exec mysql --protocol=SOCKET -NB -uroot "$MYSQL_DATABASE" -e "SELECT forward_id, transport, batch, input_bytes, output_bytes FROM flow_receipt LIMIT 0; SELECT user_id, revision, digest, password_version FROM subscription_key LIMIT 0; SELECT port_range FROM node LIMIT 0; SELECT padding_config_id FROM chain_tunnel LIMIT 0; SELECT port,padding_md5 FROM forward_port LIMIT 0; SELECT active_md5 FROM padding_scheme_config LIMIT 0"' ||
        fail "请先备份并依次执行发布包内的 001 至 005 迁移脚本，再重试更新"
    prepare
    if cmp -s "$stage/compose.yml" docker-compose.yml; then
        compose up -d --wait --wait-timeout 180
        return
    fi
    echo "更新将替换 Compose，默认仅在本机开放网页。请先检查 .env 中的 PANEL_BIND、WS_ALLOWED_ORIGINS 和 AGENT_PORT"
    echo "需要旧节点过渡时，设置 LEGACY_BIND、原 BACKEND_PORT 和 AGENT_LEGACY_UNTIL（UTC，如 2027-01-01T00:00:00Z，最长 30 天）"
    echo "旧入口仅在受控网络临时开放。需兼容旧密码时设置 PASSWORD_HASH_UPGRADE=false"
    echo "订阅默认使用只读令牌。兼容旧密码查询需另设 SUBSCRIPTION_LEGACY_UNTIL（UTC，最长 30 天）"
    echo "本步骤不执行 DDL。请先核对随版迁移 SQL、备份及回滚方案"
    read -rp '确认已准备好配置和迁移时请输入 UPDATE ' answer
    [[ "$answer" == UPDATE ]] || return 0
    validate_and_pull .env
    backup
    cp -p -- docker-compose.yml "$stage/previous.yml"
    mv -f -- "$stage/previous.yml" docker-compose.previous.yml
    mv -f -- "$stage/compose.yml" docker-compose.yml
    compose up -d --wait --wait-timeout 180
    echo "应用已更新。原配置保存在 docker-compose.previous.yml，节点请在面板逐台迁移"
}

cleanup() {
    if [[ -n "$stage" && "$stage" == "$PWD"/.flit.???????? && -d "$stage" && ! -L "$stage" ]]; then
        local dir
        for dir in "$stage/new-pki" "$stage/deployment/.flit-db-tls"; do
            if [[ -d "$dir" && ! -L "$dir" ]]; then
                rm -f -- "$dir"/{mysql.csr,ca.key,app-grants.sh,server/ca.crt,server/server.key,server/server.crt,client/ca.p12}
                rmdir -- "$dir"/{server,client} "$dir" 2>/dev/null || true
            fi
        done
        if [[ -d "$stage/deployment" && ! -L "$stage/deployment" ]]; then
            rm -f -- "$stage"/deployment/{.env,docker-compose.yml,gost.sql}
            rmdir -- "$stage/deployment" || true
        fi
        rm -f -- "$stage"/{db.ext,keygen.log,server.crt}
        rm -f -- "$stage"/{new.env,backup.sql,compose.yml,previous.yml,SHA256SUMS,gost.sql,docker-compose-v4.yml,docker-compose-v6.yml}
        rmdir -- "$stage" || true
    fi
}

main() {
    local command=${1:-menu} choice answer origin=
    if [[ "$command" == --help ]]; then
        echo "bash panel_install.sh [--install|--update|--backup|--uninstall|--init-db-tls|--renew-db-tls|--stage-mysql84 恢复包目录] [--offline 发布目录]"
        return
    fi
    if [[ "$command" == --stage-mysql84 ]]; then
        [[ -n "${2:-}" ]] || fail "请指定通过演练的恢复包目录"
        origin=$2
        shift
    fi
    if (($# > 1)); then
        [[ $# == 3 && "$2" == --offline && -d "$3" ]] || fail "无效的离线发布目录"
        offline=$(cd "$3" && pwd -P)
    fi
    for tool in docker timeout flock openssl sha256sum awk; do command -v "$tool" >/dev/null || fail "缺少 $tool"; done
    timeout 15 docker compose version >/dev/null
    timeout 15 docker info >/dev/null
    exec 9>.flit-install.lock
    flock -n 9 || fail "已有面板操作在执行"
    stage=$(mktemp -d "$PWD/.flit.XXXXXXXX")
    trap cleanup EXIT
    if [[ "$command" == menu ]]; then
        echo "1 安装面板    2 更新应用    3 卸载服务并保留数据    4 备份数据库    5 退出"
        read -rp '选择 [1-5] ' choice
        command=$choice
    fi
    case "$command" in
        --init-db-tls) make_mysql_tls "$PWD/.flit-db-tls" ;;
        --renew-db-tls) renew_mysql_tls ;;
        --stage-mysql84) stage_mysql84 "$origin" ;;
        1|--install) install_panel ;;
        2|--update) update_panel ;;
        3|--uninstall)
            read -rp '确认停止并移除服务容器，保留配置、数据卷和节点 CA？请输入 YES ' answer
            if [[ "$answer" == YES ]]; then compose down; fi ;;
        4|--backup) backup ;;
        5) return ;;
        *) fail "无效选择" ;;
    esac
}

main "$@"
