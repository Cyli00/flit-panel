#!/usr/bin/env bash
set -Eeuo pipefail
umask 077

dir=/etc/gost
unit=/etc/systemd/system/gost.service
release=https://github.com/Cyli00/flit-panel/releases/latest/download
sha256_amd64=
sha256_arm64=
stage=
rollback=$dir/.migration
switching=0
mode=${1:-menu}
offline=

fail() {
    printf '安装中止 · %s\n' "$*" >&2
    exit 1
}

service_ctl() {
    timeout 45 systemctl "$@"
}

clock_is_host_managed() {
    [[ -f /.dockerenv || -f /run/.containerenv || -e /run/systemd/container ]] && return 0
    if command -v systemd-detect-virt >/dev/null && timeout 3 systemd-detect-virt --container --quiet; then
        return 0
    fi
    local caps
    caps=$(awk '/^CapEff:/ {print $2}' /proc/self/status) || return 0
    [[ ! "$caps" =~ ^[0-9a-fA-F]{8,16}$ ]] || (( (16#${caps: -8} & (1 << 25)) == 0 ))
}

clock_property() {
    command -v timedatectl >/dev/null && timeout 3 timedatectl show -p "$1" --value 2>/dev/null
}

clock_unit() {
    local units=(chrony.service chronyd.service ntpsec.service ntp.service ntpd.service openntpd.service systemd-timesyncd.service)
    local states
    if ! states=$(timeout 15 systemctl show --no-pager -p Id -p LoadState -p ActiveState -p UnitFileState "${units[@]}"); then
        echo "无法查询系统校时服务，跳过自动安装" >&2
        return 1
    fi
    awk -v providers="${units[*]}" '
        BEGIN {
            RS=""
            count=split(providers, names)
            for (i=1; i<=count; i++) allowed[names[i]]=1
        }
        {
            delete field
            for (i=1; i<=NF; i++) {
                split($i, kv, "=")
                field[kv[1]]=kv[2]
            }
            unit=field["Id"]
            if (!(unit in allowed)) next
            if (field["LoadState"] == "not-found") { missing++; next }
            if (field["ActiveState"] ~ /^(active|activating)$/) { active=unit; exit }
            if (field["UnitFileState"] ~ /^enabled(-runtime)?$/) enabled=unit
            if (field["UnitFileState"] == "disabled" && !disabled) disabled=unit
        }
        END {
            if (active) print active
            else if (enabled) print enabled
            else if (disabled) print disabled
            else if (missing == count) print "missing"
            else print "unavailable"
        }
    ' <<< "$states"
}

install_chrony() (
    umask 022
    if command -v apt-get >/dev/null; then
        local opts=(-o Acquire::Retries=1 -o Acquire::http::Timeout=10 -o DPkg::Lock::Timeout=10)
        if ! timeout 10 apt-cache show chrony >/dev/null 2>&1; then
            timeout -k 10 75 apt-get "${opts[@]}" update || return 1
        fi
        DEBIAN_FRONTEND=noninteractive timeout -k 20 120 apt-get "${opts[@]}" -y --no-remove --no-install-recommends install chrony
    elif command -v dnf >/dev/null; then
        timeout -k 20 120 dnf -y --setopt=retries=1 install chrony
    elif command -v yum >/dev/null; then
        timeout -k 20 120 yum -y --setopt=retries=1 install chrony
    elif command -v zypper >/dev/null; then
        timeout -k 20 120 zypper --non-interactive install --no-recommends chrony
    elif command -v pacman >/dev/null; then
        timeout -k 20 120 pacman -S --needed --noconfirm chrony
    else
        return 1
    fi
)

wait_for_clock() {
    local unit=$1 deadline=$((SECONDS + 20))
    if [[ "$unit" == chrony.service || "$unit" == chronyd.service ]] && command -v chronyc >/dev/null; then
        timeout 22 chronyc -n waitsync 20 1 0 1 >/dev/null
        return
    fi
    command -v timedatectl >/dev/null || return 1
    while ((SECONDS < deadline)); do
        [[ $(clock_property NTPSynchronized) == yes ]] && return 0
        sleep 1
    done
    return 1
}

prepare_clock() {
    local unit
    if clock_is_host_managed; then
        echo "警告 · 当前环境由宿主机管理时间或缺少校时权限，请确认宿主机已同步" >&2
        return 1
    fi
    unit=$(clock_unit) || return 1
    if [[ "$unit" == missing || "$unit" == unavailable ]] && [[ $(clock_property NTP) == yes ]]; then
        unit=system
    fi
    if [[ "$unit" == missing ]]; then
        if [[ -n "$offline" ]]; then
            echo "离线模式未找到校时服务，跳过安装 Chrony" >&2
            return 1
        fi
        echo "未找到校时服务，正在安装 Chrony"
        install_chrony || return 1
        unit=$(clock_unit) || return 1
    fi
    if [[ "$unit" == unavailable || "$unit" == missing || -z "$unit" ]]; then
        echo "未找到可启用的校时服务，请检查服务是否已被屏蔽" >&2
        return 1
    fi
    if [[ "$unit" != system ]] && ! timeout 3 systemctl is-active --quiet "$unit"; then
        service_ctl enable --now "$unit" || return 1
    fi
    echo "正在确认时间同步（$unit）"
    wait_for_clock "$unit" || return 1
    echo "系统时间已同步（$unit）"
}

download() {
    local name=$1 dest=$2
    if [[ -n "$offline" ]]; then
        cp -- "$offline/$name" "$dest"
    else
        curl -fsSL --proto '=https' --proto-redir '=https' --connect-timeout 10 --max-time 180 \
            --retry 2 --retry-max-time 240 "$release/$name" -o "$dest"
    fi
}

verify_binary() {
    local arch name expected pinned
    case "$(uname -m)" in
        x86_64|amd64) arch=amd64; pinned=$sha256_amd64 ;;
        aarch64|arm64) arch=arm64; pinned=$sha256_arm64 ;;
        *) fail "目前支持 Linux amd64 和 arm64" ;;
    esac
    name=gost-$arch
    printf '[1/4] 获取并校验 %s\n' "$name"
    download SHA256SUMS "$stage/SHA256SUMS"
    expected=$(awk -v name="$name" '$2==name {print $1}' "$stage/SHA256SUMS")
    [[ $expected =~ ^[a-fA-F0-9]{64}$ ]] || fail "发布清单缺失或包含重复文件"
    if [[ -n "$pinned" && "$pinned" != "$expected" ]]; then
        fail "下载清单与面板发布版本不匹配，原服务未改动"
    fi
    download "$name" "$stage/gost"
    printf '%s  %s\n' "$expected" "$stage/gost" | sha256sum --check --status || fail "程序校验失败，原服务未改动"
    chmod 755 "$stage/gost"
    timeout 10 "$stage/gost" -V
}

check_owner() {
    local fragment
    fragment=$(service_ctl show -p FragmentPath --value gost.service) || fail "无法读取 systemd 服务信息"
    [[ -z "$fragment" || "$fragment" == "$unit" ]] || fail "检测到其他来源的 gost.service，请先核对 $fragment"
    if [[ -f "$unit" ]]; then
        if ! grep -Fxq "WorkingDirectory=$dir" "$unit" || ! grep -Fxq "ExecStart=$dir/gost" "$unit"; then
            fail "现有 gost.service 使用了自定义工作目录或启动命令，保留现场"
        fi
    fi
    for path in "$dir" "$unit" "$dir/gost" "$dir/config.json" "$dir/gost.json" "$rollback"; do
        [[ ! -L "$path" ]] || fail "路径 $path 为符号链接，请先核对"
    done
}

write_service() {
    if [[ ! -f "$unit" ]]; then
        local tmp
        tmp=$(mktemp "$unit.XXXXXX")
        cat > "$tmp" <<EOF
[Unit]
Description=Flit GOST Agent
After=network-online.target
Wants=network-online.target

[Service]
WorkingDirectory=$dir
ExecStart=$dir/gost
Restart=on-failure
RestartSec=5
UMask=0077
NoNewPrivileges=yes

[Install]
WantedBy=multi-user.target
EOF
        chmod 644 "$tmp"
        mv -f -- "$tmp" "$unit"
    fi
    service_ctl daemon-reload
    service_ctl enable gost.service
}

identity_state() {
    (cd "$1" && timeout 15 ./gost -check)
}

erase_snapshot() {
    [[ "$rollback" == "$dir/.migration" && -f "$rollback/managed" ]] || return 1
    rm -f -- "$rollback"/{gost,config.json,running,enabled,created-unit,created-data,managed,started}
    rmdir -- "$rollback"
}

restore() {
    [[ -f "$rollback/managed" ]] || return 1
    if [[ -f "$rollback/started" && "$mode" != --update ]]; then
        local state
        state=$(identity_state "$dir") || {
            echo "暂时无法确认安全接入状态，保留现场。网络恢复后执行 bash /etc/gost/flit-install.sh --recover" >&2
            return 1
        }
        if [[ "$state" == active ]]; then
            echo "面板已启用新身份，旧凭据已失效。保留新版本，请检查 gost.service" >&2
            return 1
        fi
        [[ "$state" == pending ]] || return 1
    fi
    if [[ -f "$unit" ]]; then
        service_ctl stop gost.service || return 1
        if [[ ! -f "$rollback/enabled" ]]; then
            service_ctl disable gost.service || return 1
        fi
    fi
    for item in gost config.json; do
        if [[ -f "$rollback/$item" ]]; then
            cp -p -- "$rollback/$item" "$dir/.$item.restore" || return 1
            mv -f -- "$dir/.$item.restore" "$dir/$item" || return 1
        else
            rm -f -- "$dir/$item" || return 1
        fi
    done
    if [[ -f "$rollback/created-unit" ]]; then rm -f -- "$unit" || return 1; fi
    if [[ -f "$rollback/created-data" ]]; then rm -f -- "$dir/gost.json" || return 1; fi
    service_ctl daemon-reload || return 1
    if [[ -f "$rollback/running" ]]; then
        service_ctl start gost.service && service_ctl is-active --quiet gost.service || return 1
    fi
    erase_snapshot || return 1
    echo "已恢复原服务和管理配置，原有转发配置未改动"
}

finish() {
    local result=$?
    trap - EXIT INT TERM
    if ((switching)); then
        restore || echo "恢复未完成，备份仍在 $rollback" >&2
    fi
    if [[ -n "$stage" && "$stage" == "$dir"/.stage.* && -d "$stage" ]]; then
        rm -f -- "$stage"/{gost,config.json,SHA256SUMS,gost.json,flit-install.sh}
        rmdir -- "$stage" || true
    fi
    exit "$result"
}

snapshot() {
    local backup
    backup=$(mktemp -d "$dir/.snapshot.XXXXXXXX")
    if service_ctl is-active --quiet gost.service; then touch "$backup/running"; fi
    if service_ctl is-enabled --quiet gost.service; then touch "$backup/enabled"; fi
    if [[ ! -f "$unit" ]]; then touch "$backup/created-unit"; fi
    if [[ ! -f "$dir/gost.json" ]]; then touch "$backup/created-data"; fi
    for item in config.json gost; do
        if [[ -f "$dir/$item" ]]; then cp -p -- "$dir/$item" "$backup/"; fi
    done
    if [[ -f "$dir/gost.json" ]]; then
        cp -- "$dir/gost.json" "$backup/gost.json"
        chmod 600 "$backup/gost.json"
        mv -f -- "$backup/gost.json" "$dir/gost.json.before-migration"
    fi
    printf '%s\n' "$mode" > "$backup/managed"
    mv -T -- "$backup" "$rollback"
    switching=1
}

install_agent() {
    [[ ! -e "$rollback" ]] || fail "存在未完成的安装，请先执行 bash /etc/gost/flit-install.sh --recover"
    if [[ -f "$dir/gost" || -f "$unit" || -f "$dir/config.json" ]]; then
        [[ -f "$dir/config.json" && -s "$dir/gost.json" ]] || fail "原配置不完整，已停止以免覆盖"
        echo "检测到已有节点，将保留节点 ID、业务端口和隧道配置。切换时现有连接可能中断"
    fi
    if [[ "$mode" == --update && ! -f "$dir/config.json" ]]; then fail "首次安装请使用面板的安装命令"; fi
    stage=$(mktemp -d "$dir/.stage.XXXXXXXX")
    if ! prepare_clock </dev/null; then
        echo "警告 · 未确认系统时间同步，继续安装并严格校验证书。请检查 NTP 服务、时间源及系统时间" >&2
    fi
    verify_binary
    echo "[2/4] 检查节点身份、面板证书和转发配置"
    if [[ "$mode" == --update ]]; then
        cp -- "$dir/config.json" "$stage/config.json"
        [[ $(identity_state "$stage") == active ]] || fail "旧版节点请在面板点击「安全迁移」，使用该节点的专属命令"
    else
        local previous=()
        if [[ -f "$dir/config.json" ]]; then previous=(-previous "$dir/config.json"); fi
        (cd "$stage" && timeout 35 ./gost -enroll "${previous[@]}") || fail "注册失败，原服务未改动。请核对系统时间、节点、接入地址和邀请有效期"
        if [[ -n "${FLIT_CA_SHA256:-}" ]]; then echo "已验证 CA SHA-256  $FLIT_CA_SHA256"; fi
    fi
    if [[ -s "$dir/gost.json" ]]; then
        cp -- "$dir/gost.json" "$stage/gost.json"
    else
        echo '{}' > "$stage/gost.json"
    fi
    (cd "$stage" && timeout 15 ./gost -C gost.json -O json >/dev/null) || fail "转发配置校验失败，原服务未改动"
    if cmp -s "$stage/config.json" "$dir/config.json" && cmp -s "$stage/gost" "$dir/gost" && service_ctl is-active --quiet gost.service; then
        echo "该节点已完成安装，无需重启"
        return
    fi
    echo "[3/4] 备份并切换 gost.service"
    cp -- "${BASH_SOURCE[0]}" "$stage/flit-install.sh"
    mv -fT -- "$stage/flit-install.sh" "$dir/flit-install.sh"
    snapshot
    if [[ -f "$rollback/running" ]]; then service_ctl stop gost.service; fi
    if [[ -f "$rollback/created-data" ]]; then mv -- "$stage/gost.json" "$dir/gost.json"; fi
    mv -f -- "$stage/gost" "$dir/gost"
    mv -f -- "$stage/config.json" "$dir/config.json"
    chmod 600 "$dir/config.json" "$dir/gost.json"
    write_service
    touch "$rollback/started"
    service_ctl start gost.service
    echo "[4/4] 等待服务运行和面板确认"
    local current
    for ((i=0; i<15; i++)); do
        if service_ctl is-active --quiet gost.service && current=$(identity_state "$dir") && [[ "$current" == active ]]; then
            switching=0
            erase_snapshot
            echo "安全接入成功。原有隧道可继续与旧节点通信，请在面板确认在线和流量"
            if ! command -v tcpkill >/dev/null; then echo "未找到可选工具 tcpkill，强制断开旧连接时可能需要安装 dsniff"; fi
            return
        fi
        sleep 1
    done
    fail "节点未按时就绪"
}

main() {
    if [[ "$mode" == --help || "$mode" == -h ]]; then
        echo "安装与迁移请复制面板中的专属命令。可用 --sync-time、--status、--update、--recover、--uninstall，支持 --offline 发布目录"
        return
    fi
    [[ "$EUID" == 0 && "$(uname -s)" == Linux ]] || fail "请以 root 身份在 Linux 上运行"
    for tool in systemctl timeout flock sha256sum awk; do command -v "$tool" >/dev/null || fail "请先安装 $tool"; done
    if [[ "$mode" == menu ]]; then
        printf '%s\n' '1. 安装或迁移现有节点' '2. 更新已接入节点' '3. 查看状态' '4. 恢复中断的安装' '5. 卸载服务，保留转发配置'
        read -rp "请选择操作 [1-5] " choice
        case "$choice" in
            1) echo "请到面板节点页，复制对应节点的安装或安全迁移命令，直接在本机执行"; return ;;
            2) mode=--update ;;
            3) mode=--status ;;
            4) mode=--recover ;;
            5) mode=--uninstall ;;
            *) fail "无效选择" ;;
        esac
    fi
    if (($#>1)); then
        [[ $# == 3 && "$2" == --offline && -d "$3" ]] || fail "新版不再接受旧密钥，请复制面板生成的安装命令"
        offline=$(cd "$3" && pwd -P)
    fi
    exec 9>/run/gost-install.lock
    flock -n 9 || fail "另一个安装进程正在运行"
    check_owner
    trap finish EXIT
    trap 'exit 130' INT TERM
    case "$mode" in
        --sync-time)
            prepare_clock </dev/null || fail "未确认系统时间同步，请检查宿主机和 NTP 服务" ;;
        --enroll|--update)
            mkdir -p -- "$dir"
            install_agent ;;
        --status)
            service_ctl status --no-pager gost.service
            identity_state "$dir" ;;
        --recover)
            [[ -f "$rollback/managed" ]] || fail "没有待恢复的安装"
            mode=$(<"$rollback/managed")
            if [[ -f "$rollback/started" ]] && service_ctl is-active --quiet gost.service && [[ $(identity_state "$dir") == active ]]; then
                erase_snapshot
                echo "新版本已运行，完成清理"
            else
                restore || fail "无法自动恢复，请检查网络和服务日志"
            fi ;;
        --uninstall)
            [[ -f "$unit" && ! -e "$rollback" ]] || fail "无可卸载服务或安装尚未完成"
            read -rp "停止服务并删除程序和管理凭据，保留 gost.json。确认请输入 YES " answer
            [[ "$answer" == YES ]] || return 0
            service_ctl disable --now gost.service
            rm -f -- "$unit" "$dir/gost" "$dir/config.json" "$dir/flit-install.sh"
            service_ctl daemon-reload
            echo "已卸载，请在面板吊销旧凭据" ;;
        *) fail "未知操作，请使用 --help" ;;
    esac
}

main "$@"
