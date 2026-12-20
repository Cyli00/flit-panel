#!/usr/bin/env bash
set -Eeuo pipefail
umask 077

release=https://github.com/Cyli00/flit-panel/releases/latest/download
stage=
offline=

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
    mv -- "$stage/$stack" "$stage/compose.yml"
    if grep -q ':dev$' "$stage/compose.yml"; then fail "请选择已发布且包含镜像摘要的版本"; fi
    grep -Eq 'image: ghcr.io/cyli00/flit-panel/backend@sha256:[a-f0-9]{64}$' "$stage/compose.yml" || fail "后端镜像缺少摘要"
    grep -Eq 'image: ghcr.io/cyli00/flit-panel/frontend@sha256:[a-f0-9]{64}$' "$stage/compose.yml" || fail "前端镜像缺少摘要"
}

validate_and_pull() {
    local envfile=$1
    timeout 30 docker compose --project-directory "$PWD" --env-file "$envfile" -f "$stage/compose.yml" config --quiet
    timeout 600 docker compose --project-directory "$PWD" --env-file "$envfile" -f "$stage/compose.yml" pull
}

ensure_port() {
    [[ "$1" =~ ^[1-9][0-9]{0,4}$ ]] && ((10#$1 <= 65535)) || fail "端口必须是 1 到 65535 之间的整数"
}

install_panel() {
    for file in .env docker-compose.yml gost.sql; do
        [[ ! -e "$file" && ! -L "$file" ]] || fail "$file 已存在，请使用更新或恢复原部署"
    done
    if timeout 15 docker volume inspect mysql_data >/dev/null 2>&1 || timeout 15 docker volume inspect flit_agent_pki >/dev/null 2>&1; then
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
    mv -- "$stage/new.env" .env
    mv -- "$stage/gost.sql" gost.sql
    mv -- "$stage/compose.yml" docker-compose.yml
    compose up -d --wait --wait-timeout 180
    echo "面板监听 127.0.0.1:$frontend。请使用 SSH 本地转发或配置 HTTPS 反向代理，在 .env 中设置可信 WS_ALLOWED_ORIGINS"
    echo "首次登录 admin_user / admin_user，请立即改密。网站配置中的节点接入地址填写节点可达的主机和端口 $agent"
    echo "节点 CA 位于 flit_agent_pki 卷，需与 .env 和数据库一起安全备份"
}

backup() {
    local name
    name="database_backup_$(date -u +%Y%m%d_%H%M%S).sql"
    [[ ! -e "$name" ]] || fail "同名备份已存在"
    compose exec -T mysql sh -ec 'export MYSQL_PWD="$MYSQL_PASSWORD"; exec mysqldump --single-transaction --set-gtid-purged=OFF --no-tablespaces --triggers --hex-blob --default-character-set=utf8mb4 -u"$MYSQL_USER" "$MYSQL_DATABASE"' > "$stage/backup.sql"
    grep -q 'CREATE TABLE' "$stage/backup.sql" || fail "导出结果没有表结构"
    mv -- "$stage/backup.sql" "$name"
    echo "已导出 $name。另请备份 .env 和 flit_agent_pki 卷，SQL 不包含节点 CA"
}

update_panel() {
    [[ -f docker-compose.yml && -f .env && -f gost.sql ]] || fail "请在原部署目录运行"
    local version
    version=$(compose exec -T mysql sh -ec 'export MYSQL_PWD="$MYSQL_PASSWORD"; exec mysql -NBu"$MYSQL_USER" "$MYSQL_DATABASE" -e "SELECT VERSION()"')
    [[ $version == 5.7.* ]] || fail "请先核对数据库版本，禁止跨版本直接挂载旧卷"
    if ! grep -Eq 'springboot-backend:1\.4\.3|ghcr.io/cyli00/flit-panel/backend@sha256:' docker-compose.yml; then
        fail "仅支持从 1.4.3 或本仓库已发布版本更新。更早版本需先在隔离副本升级到 1.4.3"
    fi
    compose exec -T mysql sh -ec 'export MYSQL_PWD="$MYSQL_PASSWORD"; exec mysql -NBu"$MYSQL_USER" "$MYSQL_DATABASE" -e "SELECT forward_id, transport, batch, input_bytes, output_bytes FROM flow_receipt LIMIT 0; SELECT user_id, revision, digest, password_version FROM subscription_key LIMIT 0"' ||
        fail "请先备份并执行发布包内的 001_add_indexes.sql、002_flow_receipt.sql 和 003_subscription_key.sql，再重试更新"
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
    if [[ -n "$stage" && "$stage" == "$PWD"/.flit.???????? && -d "$stage" ]]; then
        rm -f -- "$stage"/{new.env,backup.sql,compose.yml,previous.yml,SHA256SUMS,gost.sql,docker-compose-v4.yml,docker-compose-v6.yml}
        rmdir -- "$stage" || true
    fi
}

main() {
    local command=${1:-menu} choice answer
    if [[ "$command" == --help ]]; then
        echo "bash panel_install.sh [--install|--update|--backup|--uninstall] [--offline 发布目录]"
        return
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
