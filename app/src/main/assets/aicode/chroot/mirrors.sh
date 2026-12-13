#!/bin/sh

_chroot_mirror_field() {
    awk -F= -v key="$1" '$1 == key {
        if (++n != 1 || NF != 2) exit 1
        v = $2
        if (v ~ /^".*"$/ || v ~ /^\047.*\047$/) v = substr(v, 2, length(v)-2)
        if (v !~ /^[a-z0-9][a-z0-9.-]*$/) exit 1
        print v
    } END { if (!n) exit 1 }' "$release" 2>/dev/null
}

_chroot_mirror_probe() {
    case "$distro" in
        alpine)
            version=$(_chroot_mirror_field VERSION_ID) || return 1
            case "$version" in
                *.*.*) version=${version%.*} ;;
                *.*) ;;
                *) return 1 ;;
            esac
            case "$version" in *[!0-9.]*|.*|*.|*.*.*) return 1 ;; esac
            arch=$(uname -m) || return 1
            case "$arch" in
                armv7l|armv8l) arch=armv7 ;; i?86) arch=x86 ;;
                aarch64|armv7|x86_64|x86|ppc64le|riscv64|s390x) ;;
                *) return 1 ;;
            esac
            official=dl-cdn.alpinelinux.org
            index=alpine/v$version/main/$arch/APKINDEX.tar.gz ;;
        *)
            suite=$(_chroot_mirror_field VERSION_CODENAME) || return 1
            case "$suite" in *[!a-z]*) return 1 ;; esac
            repo=debian official=deb.debian.org
            if [ "$distro" = ubuntu ]; then
                arch=$(dpkg --print-architecture 2>/dev/null || uname -m) || return 1
                case "$arch" in
                    amd64|i386|x86_64|i?86) repo=ubuntu official=archive.ubuntu.com ;;
                    *) repo=ubuntu-ports official=ports.ubuntu.com ;;
                esac
            fi
            index=$repo/dists/$suite/Release ;;
    esac
    if command -v curl >/dev/null 2>&1; then client=curl
    elif command -v wget >/dev/null 2>&1; then client=wget
    else printf '缺少 curl 或 wget，无法检测。\n'; return 1; fi
    reachable=1
    for host in "$official" $mirrors; do
        url=https://$host/$index
        code=
        if [ "$client" = curl ]; then
            code=$(curl -q -fsSIL --proto '=https' --max-time 6 -o /dev/null -w '%{http_code}' "$url" 2>/dev/null) || code=
        elif HOME=/dev/null WGETRC=/dev/null wget -q --spider -T 6 -O /dev/null "$url" 2>/dev/null; then
            code=200
        fi
        case "$code" in
            2[0-9][0-9]) printf '  %s：索引可访问\n' "$host"; reachable=0 ;;
            *) printf '  %s：未能访问索引\n' "$host" ;;
        esac
    done
    return "$reachable"
}

_chroot_mirror_parse() {
    bytes=$(stat -c %s "$1") || return 1
    [ "$bytes" -le 1048576 ] && text=$(tr -d '\000' < "$1" && printf .) || return 1
    [ "${#text}" -eq "$((bytes+1))" ] || return 1
    unset text
    awk -v os="$distro" -v dest="$target" -v mirrors=" $mirrors " -v bytes="$bytes" -v mode="$2" '
    function fail() { bad=1; exit 1 }
    function trim(s) { sub(/^[ \t]+/, "", s); sub(/[ \t\r]+$/, "", s); return s }
    function replace(url, suites,    body,h,known,official,newhost,u) {
        if (url !~ /^https?:\/\//) return url
        body=substr(url,index(url,"//")+2)
        split(body,u,"/"); h=u[1]
        known=index(mirrors," " h " ")
        if (os=="alpine" && body ~ /^[^\/]+\/alpine\/(v[0-9]+\.[0-9]+|edge|latest-stable)\/(main|community|testing)\/?$/ &&
            (known || h ~ /^dl-(cdn|[0-9]+)\.alpinelinux\.org$/)) official="dl-cdn.alpinelinux.org"
        if (os=="debian" && body ~ /^[^\/]+\/debian\/?$/ &&
            (known || h ~ /^(deb|ftp(\.[a-z][a-z])?)\.debian\.org$/)) official="deb.debian.org"
        if (os=="debian" && body ~ /^[^\/]+\/debian-security\/?$/ &&
            (known || h ~ /^(security|deb)\.debian\.org$/)) official="security.debian.org"
        if (os=="ubuntu" && body ~ /^[^\/]+\/ubuntu-ports\/?$/ &&
            (known || h=="ports.ubuntu.com")) official="ports.ubuntu.com"
        if (os=="ubuntu" && body ~ /^[^\/]+\/ubuntu\/?$/ &&
            (known || h ~ /^(([a-z][a-z]\.)?archive|security)\.ubuntu\.com$/))
            official=(suites ~ /^[^ \t]+-security$/ ? "security.ubuntu.com" : "archive.ubuntu.com")
        if (!official) return url
        found=1
        newhost=(dest=="official" ? (known ? official : h) : dest)
        if (newhost!=h) { changed=1; delta+=length(newhost)-length(h) }
        return substr(url,1,length(url)-length(body)) newhost substr(body,length(h)+1)
    }
    function single(line,    s,offset,a,n) {
        s=line; sub(/(^|[ \t])#.*/,"",s)
        if (!trim(s)) return line
        offset=length(s); sub(/^[ \t]+/,"",s)
        if (os=="alpine") sub(/^@[^ \t]+[ \t]+/,"",s)
        else {
            if (!sub(/^deb(-src)?[ \t]+/,"",s)) fail()
            sub(/^\[[^][]+\][ \t]+/,"",s)
        }
        offset-=length(s)
        n=split(trim(s),a,/[ \t]+/)
        if (os=="alpine" ? (n!=1 || a[1] !~ /^(\/|[a-z]+:)/) : (n<2 || a[1] !~ /^[a-zA-Z][a-zA-Z0-9+.-]*:/)) fail()
        return substr(line,1,offset) replace(a[1],a[2]) substr(line,offset+length(a[1])+1)
    }
    function stanza(    k,j,s,t,v,count) {
        if (!field) return
        field=""
        for (k in seen) delete seen[k]
        if (enabled ~ /^(no|false|0)$/) return
        if (enabled !~ /^(yes|true|1)?$/ || types !~ /^(deb|deb-src)([ \t]+(deb|deb-src))*$/ || !suites) fail()
        for (j=start;j<NR+end;j++) if (pos[j]) {
            s=substr(lines[j],pos[j]); t=substr(lines[j],1,pos[j]-1)
            while (match(s,/[^ \t\r]+/)) {
                t=t substr(s,1,RSTART-1); v=substr(s,RSTART,RLENGTH); s=substr(s,RSTART+RLENGTH)
                if (v ~ /^#/) { t=t v; break }
                if (v !~ /^[a-zA-Z][a-zA-Z0-9+.-]*:/) fail()
                v=replace(v,suites)
                if (seen[v]++) fail()
                t=t v; count++
            }
            lines[j]=t s
        }
        if (!count) fail()
    }
    {
        total+=length($0)+1; lines[NR]=$0
        if (FILENAME !~ /\.sources$/) { lines[NR]=single($0); next }
        if (/^[ \t]*#/) next
        if (/^[ \t\r]*$/) { stanza(); next }
        p=1
        if (/^[ \t]/) { if (!field) fail() }
        else {
            if (!field) { start=NR; types=suites=enabled="" }
            if (!match($0,/^[a-zA-Z0-9-]+:/)) fail()
            p=RLENGTH+1; field=tolower(substr($0,1,p-2))
            if (seen[field]++) fail()
        }
        value=trim(substr($0,p))
        if (field=="uris") pos[NR]=p
        if (field=="types") types=trim(types " " value)
        if (field=="suites") suites=trim(suites " " value)
        if (field=="enabled") enabled=tolower(trim(enabled " " value))
    }
    END {
        if (bad || total<bytes || total>bytes+1) exit 1
        end=1; stanza()
        if (mode=="check") print changed ? "edit:" (bytes+delta) : (found ? "same" : "skip")
        else for (i=1;i<=NR;i++) printf "%s%s",lines[i],(i<NR || total==bytes ? "\n" : "")
    }' "$1"
}

_chroot_mirror_state() {
    [ ! -L /etc ] && [ ! -L "$dir" ] && [ ! -L "${1%/*}" ] && [ ! -L "$1" ] && [ -f "$1" ] &&
        [ "$(stat -c %h "$1")" = 1 ] && [ "$(stat -c %d "$1")" = "$device" ] || return 1
    meta=$(stat -c '%i:%a:%u:%g:%s:%Y' "$1") && digest=$(sha256sum < "$1") || return 1
    printf '%s:%s\n' "$meta" "${digest%% *}"
}

_chroot_mirror_plan() (
    if [ "$PMGR" = apt ]; then
        parts=$dir/sources.list.d
        [ ! -L "$parts" ] && { [ ! -e "$parts" ] || [ -d "$parts" ]; } || return 1
        set -- "$dir/sources.list" "$parts"/*.list "$parts"/*.sources
    else
        set -- "$dir/repositories"
    fi
    for f do
        [ ! -L "$f" ] || return 1
        [ -e "$f" ] || continue
        case "${f##*/}" in *[!a-zA-Z0-9_.-]*) return 1 ;; esac
        state=$(_chroot_mirror_state "$f") && action=$(_chroot_mirror_parse "$f" check) || return 1
        case "$action" in skip|edit:[0-9]*|same) ;; *) return 1 ;; esac
        printf '%s:%s:%s\n' "${f#"$dir"/}" "$state" "$action"
    done
)

_chroot_mirror_rollback() {
    trap '' HUP INT TERM
    restored=yes
    for item in $started; do
        rel=${item%%:*}; file=$dir/$rel; saved=$backup/$rel
        current=$(_chroot_mirror_state "$file") || { restored=no; continue; }
        if [ "$current" = "${item#*:}" ]; then
            cmp -s "$saved.undo" "$saved" && mv -f "$saved.undo" "$file" &&
                cmp -s "$saved" "$file" || restored=no
        elif ! cmp -s "$saved" "$file"; then restored=no; fi
    done
    if [ "$restored" = yes ]; then printf '操作失败，原源配置已恢复。\n'
    else printf '恢复不完整或有外部改动，请手动核对原备份：%s\n' "$backup"; fi
}

_chroot_mirror_apply() (
    current=$(_chroot_mirror_plan) && [ "$current" = "$plan" ] || return 1
    mkdir -m 700 "$backup" || return 1
    if [ "$PMGR" = apt ]; then mkdir -m 700 "$backup/sources.list.d" || return 1; fi
    prepared= started=
    for entry in $plan; do
        case "$entry" in *:edit:*) rel=${entry%%:*} ;; *) continue ;; esac
        file=$dir/$rel; saved=$backup/$rel
        cp -p "$file" "$saved" && cmp -s "$saved" "$file" &&
            cp -p "$saved" "$saved.undo" && cmp -s "$saved.undo" "$saved" &&
            cp -p "$saved" "$saved.new" && _chroot_mirror_parse "$saved" render > "$saved.new" || return 1
        permissions=$(stat -c '%a:%u:%g' "$file") || return 1
        for copy in "$saved" "$saved.undo" "$saved.new"; do
            [ "$(stat -c '%a:%u:%g' "$copy")" = "$permissions" ] || return 1
        done
        [ "$(stat -c %s "$saved.new")" = "${entry##*:}" ] && cmp -s "$saved" "$file" || return 1
        state=$(_chroot_mirror_state "$saved.new") || return 1
        prepared="$prepared $rel:$state"
    done
    current=$(_chroot_mirror_plan) && [ "$current" = "$plan" ] || return 1
    trap '_chroot_mirror_rollback' 0
    trap 'exit 1' HUP INT TERM
    for item in $prepared; do
        rel=${item%%:*}; file=$dir/$rel; saved=$backup/$rel
        state=$(_chroot_mirror_state "$file") || return 1
        case "$plan" in *"$rel:$state:edit"*) ;; *) return 1 ;; esac
        started="$item $started"
        mv -f "$saved.new" "$file" && [ "$(_chroot_mirror_state "$file")" = "${item#*:}" ] || return 1
    done
    case "$PMGR" in
        apt) apt-get update --error-on=any || return 1 ;;
        apk) apk update || return 1 ;;
    esac </dev/null >/dev/null 2>&1
    for item in $prepared; do
        [ "$(_chroot_mirror_state "$dir/${item%%:*}")" = "${item#*:}" ] || return 1
    done
    trap - 0 HUP INT TERM
    for rel in $files; do rm -f "$backup/$rel.undo" || :; done
)

chroot_mirror_menu() (
    set +xa
    export LC_ALL=C
    mirrors='mirrors.huaweicloud.com mirrors.tuna.tsinghua.edu.cn mirrors.ustc.edu.cn mirrors.cloud.tencent.com mirrors.aliyun.com'
    printf '\n网络与换源（不安装依赖）\n  0) 保持现状\n  1) 网络检测：仅访问官方和以下镜像的公开索引\n'
    i=2
    for host in $mirrors; do printf '  %s) %s\n' "$i" "$host"; i=$((i+1)); done
    printf '  7) 发行版官方源\n  q) 退出\n请选择 [0]：'
    IFS= read -r pick || return 2
    case "$pick" in
        0|'') return 0 ;;
        q|Q) return 2 ;;
        1) ;;
        [2-6]) set -- $mirrors; shift $((pick-2)); target=$1 ;;
        7) target=official ;;
        *) printf '选项无效。\n'; return 1 ;;
    esac
    release=/etc/os-release
    if [ -L "$release" ]; then
        case "$(readlink "$release")" in ../usr/lib/os-release|/usr/lib/os-release) release=/usr/lib/os-release ;; esac
    elif [ ! -e "$release" ]; then release=/usr/lib/os-release; fi
    if [ -L /etc ] || [ -L "$release" ] || [ ! -f "$release" ] || ! distro=$(_chroot_mirror_field ID); then
        printf '无法安全识别发行版。\n'; return 1
    fi
    case "${PMGR:-}:$distro" in
        apk:alpine) dir=/etc/apk; updater=apk; official=dl-cdn.alpinelinux.org ;;
        apt:debian) dir=/etc/apt; updater=apt-get; official='deb.debian.org、security.debian.org' ;;
        apt:ubuntu) dir=/etc/apt; updater=apt-get; official='ports.ubuntu.com、archive.ubuntu.com、security.ubuntu.com' ;;
        *) printf '暂不支持该发行版或包管理器。\n'; return 1 ;;
    esac
    if [ "$pick" = 1 ]; then
        chroot_confirm '联网检测官方及上述五个镜像的索引可访问性？不验证包完整性，不改源。' || return 2
        _chroot_mirror_probe || { printf '无法验证网络或发行版索引。\n'; return 1; }
        return 0
    fi
    if ! command -v "$updater" >/dev/null || [ -L "$dir" ] || [ ! -d "$dir" ] ||
        ! device=$(stat -c %d "$dir") || ! plan=$(_chroot_mirror_plan 2>/dev/null); then
        printf '源文件格式不支持、存在链接冲突或无法安全备份，未换源。\n'; return 1
    fi
    files=
    for entry in $plan; do
        case "$entry" in *:edit:*) files="$files ${entry%%:*}" ;; esac
    done
    if [ -z "$files" ]; then
        case "$plan" in *:same*) printf '可识别的源已是所选目标，未更新。\n'; return 0 ;; esac
        printf '未找到可安全替换的官方或已知镜像源。\n'; return 1
    fi
    stamp=$(date +%Y%m%d-%H%M%S) || return 1
    backup=$dir/.aicode-mirror-$stamp-$$
    label=$target
    if [ "$target" = official ]; then label="发行版官方源（$official）"; fi
    printf '发行版：%s，目标：%s（仅替换匹配的源地址）\n' "$distro" "$label"
    for rel in $files; do printf '  %s/%s\n' "$dir" "$rel"; done
    printf '原配置备份与恢复位置：%s（按原相对路径保存）\n' "$backup"
    chroot_confirm '确认备份、写入并联网更新全部已启用源的索引？失败将尝试恢复配置。' || return 2
    if ! _chroot_mirror_apply 2>/dev/null; then
        printf '换源失败，请检查配置冲突、备份条件或网络。\n'; return 1
    fi
    printf '已更换镜像并更新索引，未安装依赖。\n'
)
