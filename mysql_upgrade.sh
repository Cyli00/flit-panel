#!/usr/bin/env bash
set -Eeuo pipefail
umask 077

v57=mysql:5.7.44@sha256:4bc6bc963e6d8443453676cae56536f4b8156d78bae03c0145cbe47c2aad73bb
v80=mysql:8.0.46@sha256:7dcddc01f13bab2f15cde676d44d01f61fc9f99fe7785e86196dfc07d358ae2b
v84=mysql:8.4.13.1@sha256:2eefa37102820b382a2655dd5f0d3c237dc9e7101881cf8606f0552b134676ac
db=
work=
limit=${FLIT_RESTORE_TIMEOUT:-3600}

fail() {
    echo "迁移演练中止 · $*" >&2
    exit 1
}

stop_db() {
    if [[ -n "$db" ]]; then
        timeout 45 docker stop -t 30 "$db" >/dev/null
        db=
    fi
}

cleanup() {
    if [[ -n "$db" ]] && timeout 10 docker container inspect "$db" >/dev/null 2>&1; then
        stop_db || echo "临时容器未停止，请检查 $db" >&2
    fi
    if [[ -n "$work" && "$work" == "$root"/.flit-restore.???????? && -d "$work" && ! -L "$work" ]]; then
        rm -f -- "$work"/{source.sha256,restore.sql,SHA256SUMS,stage-*.sql,*.stats,*.check,*.err,collations}
        rmdir -- "$work" || echo "请检查演练目录 $work" >&2
    fi
}

client() {
    timeout "$limit" docker exec -i --user mysql -e MYSQL_PWD="$password" "$db" "$@" --user=loader --protocol=SOCKET flit_restore
}

sql() {
    client mysql --batch --skip-column-names --binary-mode --local-infile=0 --skip-reconnect --default-character-set=utf8mb4 "$@"
}

start_db() {
    local image=$1
    password=$(openssl rand -hex 24)
    db=$(timeout 420 docker run -d --rm --network none --log-driver none --memory 880m --cpus 0.8 --pids-limit 175 \
        --name "flit-rehearse-$tag" --label "flit.rehearsal=$tag" --ulimit nofile=8192:8192 \
        -e MYSQL_RANDOM_ROOT_PASSWORD=yes -e MYSQL_ROOT_HOST=localhost -e MYSQL_DATABASE=flit_restore \
        -e MYSQL_USER=loader -e MYSQL_PASSWORD="$password" -e TZ=Asia/Shanghai "$image" \
        --innodb-buffer-pool-size=64M --character-set-server=utf8mb4 --collation-server=utf8mb4_unicode_ci \
        --max-allowed-packet=128M --local-infile=OFF --secure-file-priv=NULL --skip-networking)
    [[ "$db" =~ ^[a-f0-9]{64}$ ]] || fail "创建隔离数据库失败"
    for _ in {1..120}; do
        if ! timeout 10 docker container inspect "$db" >/dev/null 2>&1; then fail "临时 MySQL 提前退出"; fi
        if [[ $(timeout 10 docker exec "$db" cat /proc/1/comm 2>/dev/null) == mysqld ]] && sql -e 'SELECT VERSION()' 2>/dev/null; then
            return
        fi
        sleep 1
    done
    fail "临时 MySQL 启动超时"
}

fingerprint() {
    local table unexpected
    unexpected=$(sql -e "SELECT (SELECT COUNT(*) FROM information_schema.views WHERE table_schema=DATABASE()) +
        (SELECT COUNT(*) FROM information_schema.triggers WHERE trigger_schema=DATABASE()) +
        (SELECT COUNT(*) FROM information_schema.routines WHERE routine_schema=DATABASE()) +
        (SELECT COUNT(*) FROM information_schema.events WHERE event_schema=DATABASE())")
    [[ "$unexpected" == 0 ]] || fail "发现自定义视图、触发器、存储过程或事件，需要单独审核"
    sql -e 'SELECT forward_id, transport, batch, input_bytes, output_bytes FROM flow_receipt LIMIT 0;'
    for table in "${tables[@]}"; do
        sql -e "SELECT '$table', COUNT(*) FROM \`$table\`"
    done
    for table in forward user user_tunnel; do
        sql -e "SELECT '$table', status, COUNT(*), COALESCE(SUM(in_flow),0), COALESCE(SUM(out_flow),0)
            FROM \`$table\` GROUP BY status ORDER BY status"
    done
    sql -e 'SELECT table_name,index_name,non_unique,GROUP_CONCAT(column_name ORDER BY seq_in_index)
        FROM information_schema.statistics WHERE table_schema=DATABASE()
        GROUP BY table_name,index_name,non_unique ORDER BY table_name,index_name'
    sql -e 'SELECT table_name, column_name, referenced_table_name, referenced_column_name
        FROM information_schema.key_column_usage WHERE table_schema=DATABASE() AND referenced_table_name IS NOT NULL
        ORDER BY table_name, column_name'
    sql -e 'SELECT table_name, engine, table_collation, COALESCE(auto_increment,1)
        FROM information_schema.tables WHERE table_schema=DATABASE() ORDER BY table_name;
        SELECT table_name, column_name, data_type, character_maximum_length, is_nullable, collation_name
        FROM information_schema.columns WHERE table_schema=DATABASE() ORDER BY table_name, ordinal_position'
}

preserve_collations() {
    sql -e 'SELECT table_name, table_collation FROM information_schema.tables WHERE table_schema=DATABASE()' > "$work/collations"
    LC_ALL=C awk '
        NR == FNR { collation[$1] = $2; next }
        /^CREATE TABLE / { name = $3; gsub(/`/, "", name) }
        /^\) ENGINE=/ && !/ COLLATE=/ {
            if (collation[name] !~ /^[a-zA-Z0-9_]+$/) exit 1
            if (!sub(/ DEFAULT CHARSET=[a-zA-Z0-9_]+/, "& COLLATE=" collation[name])) exit 1
        }
        { print }
    ' "$work/collations" "$1" > "$work/stage-fixed.sql" || fail "无法确定表的原始排序规则"
    mv -- "$work/stage-fixed.sql" "$1"
    rm -f -- "$work/collations"
}

restore() {
    local label=$1 image=$2 input=$3 out=$work/stage-$1.sql
    start_db "$image"
    if ! sql < "$input" > /dev/null 2>"$work/$label.err"; then
        fail "MySQL $label 导入失败，请检查单库备份、兼容性及超时设置"
    fi
    local -a tables=(forward node speed_limit statistics_flow tunnel user user_tunnel vite_config flow_receipt)
    local count names
    count=$(sql -e 'SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()')
    if [[ $(sql -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='subscription_key'") == 1 ]]; then
        tables+=(subscription_key)
    fi
    case $((count - ${#tables[@]})) in
        0) ;;
        2) tables+=(chain_tunnel forward_port) ;;
        3) tables+=(chain_tunnel forward_port padding_scheme_config) ;;
        4) tables+=(chain_tunnel forward_port padding_scheme_config node_traffic) ;;
        *) fail "业务表数量不匹配，请先核对部署版本及自定义表" ;;
    esac
    printf -v names '\x60%s\x60,' "${tables[@]}"
    sql -e "CHECK TABLE ${names%,} FOR UPGRADE" > "$work/$label.check" ||
        fail "MySQL $label 表检查失败"
    awk -v expected="$count" -F '\t' '$3 == "status" && $4 == "OK" {n++} $3 == "error" {err=1} END {exit err || n!=expected}' "$work/$label.check" ||
        fail "MySQL $label 表需要修复"
    fingerprint > "$work/$label.stats"
    client mysqldump --single-transaction --no-tablespaces --skip-comments --skip-add-locks \
        --skip-add-drop-table --skip-extended-insert --complete-insert --hex-blob --order-by-primary \
        --set-gtid-purged=OFF --default-character-set=utf8mb4 > "$out"
    if [[ "$label" == 57 ]]; then preserve_collations "$out"; fi
    LC_ALL=C sed -n '/^INSERT INTO /p' "$out" | sha256sum >> "$work/$label.stats"
    grep -q '^INSERT INTO `user`' "$out" || fail "缺少账号数据"
    stop_db
    if [[ "$label" != 57 ]]; then
        cmp -s "$work/57.stats" "$work/$label.stats" || fail "MySQL $label 与 5.7 的数据、流量、索引或外键不一致"
    fi
    echo "MySQL $label 数据与结构检查完成"
}

main() {
    if [[ ${1:-} == --help ]]; then
        echo "用法 · bash mysql_upgrade.sh 已停写导出的单库备份.sql"
        echo "依次在无网络、无宿主挂载的临时 MySQL 5.7、8.0、8.4 恢复。5.7 镜像需要 amd64。"
        echo "适用于迁移至 002、004、005 或 006 的标准面板库。需要充足的临时磁盘，默认单次操作上限 3600 秒。"
        return
    fi
    [[ $# == 1 && -f "$1" && ! -L "$1" && -s "$1" ]] || fail "需要一个非空的单库 SQL 导出文件"
    [[ "$limit" =~ ^[1-9][0-9]{1,4}$ && "$limit" -le 86400 ]] || fail "超时应为 10 到 86400 秒"
    for tool in docker timeout sha256sum openssl flock cmp mktemp awk sed; do command -v "$tool" >/dev/null || fail "缺少 $tool"; done
    root=$(pwd -P)
    exec 9>"$root/.flit-db-upgrade.lock"
    flock -n 9 || fail "同一目录已有演练任务"
    local hash target
    hash=$(sha256sum < "$1")
    hash=${hash%% *}
    target="$root/mysql84-${hash:0:16}"
    if [[ -e "$target" || -L "$target" ]]; then
        [[ -d "$target" && ! -L "$target" && $(cat "$target/source.sha256") == "$hash" ]] || fail "目标目录冲突"
        (cd "$target" && sha256sum -c --status SHA256SUMS) || fail "已有结果校验失败"
        echo "已验证相同备份 · $target"
        return
    fi
    tag=$(openssl rand -hex 10)
    work=$(mktemp -d "$root/.flit-restore.XXXXXXXX")
    trap cleanup EXIT
    trap 'exit 130' INT TERM HUP
    echo "$hash" > "$work/source.sha256"
    restore 57 "$v57" "$1"
    [[ $(sha256sum < "$1") == "$hash  -" ]] || fail "备份在演练期间发生变化"
    restore 80 "$v80" "$work/stage-57.sql"
    restore 84 "$v84" "$work/stage-80.sql"
    mv -- "$work/stage-84.sql" "$work/restore.sql"
    rm -f -- "$work"/{stage-57.sql,stage-80.sql,*.err}
    (cd "$work" && sha256sum -- restore.sql source.sha256 *.stats *.check > SHA256SUMS)
    mv -Tn -- "$work" "$target"
    [[ ! -d "$work" ]] || fail "目标目录已被占用"
    work=
    echo "已生成独立的 8.4 恢复包 · $target"
    echo "结果包含敏感业务数据，请离线保管。脚本没有变更当前部署，切换前需确认停写和回退方案。"
}

main "$@"
