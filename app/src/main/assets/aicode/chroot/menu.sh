#!/bin/sh

CHROOT_HOME=/root
CHROOT_READY=$CHROOT_HOME/.ajiu-environment-ready
CHROOT_TOOL_PATH=$PATH

chroot_confirm() {
    printf '%s [y/N]: ' "$1"
    IFS= read -r answer && { [ "$answer" = y ] || [ "$answer" = Y ]; }
}

chroot_has() {
    command -v "$1" >/dev/null 2>&1
}

chroot_tool_ready() {
    case "$1" in
        java|javac) [ -z "${JAVA_HOME:-}" ] || { [ -f "$JAVA_HOME/bin/$1" ] && [ -x "$JAVA_HOME/bin/$1" ]; return; } ;;
        unzip) unzip -v </dev/null >/dev/null 2>&1; return ;;
        curl) [ "${2:-}" != android ] || { chroot_has curl; return; } ;;
    esac
    PATH=$CHROOT_TOOL_PATH command -v "$1" >/dev/null 2>&1
}

chroot_verify() (
    case "$1:${2:-}" in unzip:*|curl:android) ;; *) PATH=$CHROOT_TOOL_PATH ;; esac
    case "$1" in
        go) go version ;;
        java|javac)
            jdk_tool=${JAVA_HOME:+$JAVA_HOME/bin/}$1
            version=$("$jdk_tool" -version 2>&1) || return 1
            major=$(printf '%s\n' "$version" | command -p awk '/^(javac |openjdk version |java version )/ {gsub(/"/, ""); split($NF, v, /[.]/); if ($1!="javac") split($3, v, /[.]/); print v[1]; exit}')
            [ "$major" -ge "${JDK_MIN:-1}" ] && { [ -z "$JDK_EXACT" ] || [ "$major" = "$JDK_EXACT" ]; } ;;
        unzip) unzip -v ;;
        composer) COMPOSER_ALLOW_SUPERUSER=1 composer --no-plugins --no-scripts --version ;;
        *) "$1" --version ;;
    esac </dev/null >/dev/null 2>&1
)

chroot_jdk_package() {
    for major in ${JDK_EXACT:-21 17}; do
        case "$PMGR" in
            apk)
                candidate=openjdk$major-jdk
                apk search -e "$candidate" | grep -q "^$candidate-[0-9]" || continue ;;
            apt)
                candidate=openjdk-$major-jdk-headless
                LC_ALL=C apt-cache policy "$candidate" | grep -q '^  Candidate: [0-9]' || continue ;;
        esac
        printf '%s\n' "$candidate"
        return 0
    done
    return 1
}

chroot_package_state() (
    release=/etc/os-release
    if [ -L "$release" ]; then
        case "$(readlink "$release")" in ../usr/lib/os-release|/usr/lib/os-release) release=/usr/lib/os-release ;; esac
    elif [ ! -e "$release" ]; then release=/usr/lib/os-release; fi
    if [ -L "$release" ] || [ ! -f "$release" ] || ! os=$(_chroot_mirror_field ID); then
        printf '无法识别镜像发行版，请检查 os-release。\n'; return 1
    fi
    printf '发行版：%s，包管理器：%s\n' "$os" "${PMGR:-未知}"
    case "$os:$PMGR" in
        alpine:apk)
            [ "$(apk --print-arch)" = aarch64 ] || { printf '需要 aarch64 架构的 Alpine。\n'; return 1; }
            [ -s /lib/apk/db/installed ] && [ -s /etc/apk/world ] || {
                printf 'apk 数据库或 world 缺失，请核对镜像，不要清空数据库。\n'; return 1; }
            grep -Eq '^[[:space:]]*[^#[:space:]]' /etc/apk/repositories || { printf '未找到可用的 apk 源。\n'; return 1; }
            if [ "$1" = repair ]; then
                chroot_confirm '运行 apk fix 修复已安装软件包？可能联网并执行软件包脚本，不继续原安装。' || return 2
                apk fix || return 1
            fi ;;
        debian:apt|ubuntu:apt)
            [ "$(dpkg --print-architecture)" = arm64 ] || { printf '需要 arm64 架构的 Debian 或 Ubuntu。\n'; return 1; }
            [ -s /var/lib/dpkg/status ] || { printf 'dpkg 状态数据库缺失，请先核对镜像。\n'; return 1; }
            enabled=no
            for f in /etc/apt/sources.list /etc/apt/sources.list.d/*.list /etc/apt/sources.list.d/*.sources; do
                [ -f "$f" ] || continue
                case "$f" in
                    *.list) grep -Eq '^[[:space:]]*deb[[:space:]]' "$f" && enabled=yes ;;
                    *.sources) awk 'BEGIN { RS=""; FS="\n" } {
                        types=uris=suites=disabled=0
                        for(i=1;i<=NF;i++) {
                            line=tolower($i)
                            if(line ~ /^types:.*[ \t]deb([ \t]|$)/) types=1
                            if(line ~ /^uris:[ \t]*[^ \t]/) uris=1
                            if(line ~ /^suites:[ \t]*[^ \t]/) suites=1
                            if(line ~ /^enabled:[ \t]*(no|false|0)/) disabled=1
                        }
                        if(types && uris && suites && !disabled) found=1
                    } END {exit !found}' "$f" && enabled=yes ;;
                esac
            done
            [ "$enabled" = yes ] || { printf '未发现启用的 apt 源，请检查 sources.list 或 deb822 文件。\n'; return 1; }
            if [ "$1" = repair ]; then
                chroot_confirm '运行 dpkg --configure -a 配置未完成的软件包？维护脚本可能联网，不继续原安装。' || return 2
                DEBIAN_FRONTEND=noninteractive dpkg --configure -a || return 1
            fi
            audit=$(dpkg --audit) || { printf '无法检查 dpkg，请检查锁和数据库。\n'; return 1; }
            if [ -n "$audit" ]; then printf 'dpkg 检测到未完成的配置，请回到菜单选择 r 检查修复。\n'; return 1; fi ;;
        *) printf '发行版与包管理器不匹配，暂不支持自动操作。\n'; return 1 ;;
    esac
    printf '软件包环境检查通过。\n'
)

chroot_install_packages() (
    cd "$CHROOT_HOME" || return 1
    unset ENV BASH_ENV CDPATH JAVA_TOOL_OPTIONS _JAVA_OPTIONS JDK_JAVA_OPTIONS JDK_JAVAC_OPTIONS NODE_OPTIONS PYTHONPATH PYTHONHOME
    tools='bash curl rg git'
    JDK_MIN=1
    JDK_EXACT=
    for runtime in $1; do
        case "$runtime" in
            node) tools="$tools node npm" ;;
            python) tools="$tools python3 pip3" ;;
            java|java17|java21) tools="$tools java javac"; JDK_EXACT=${runtime#java} ;;
            android) tools="$tools java javac unzip"; JDK_MIN=17 ;;
            go) tools="$tools go" ;;
            rust) tools="$tools rustc cargo" ;;
            php) tools="$tools php composer" ;;
            *) return 1 ;;
        esac
    done
    case " $tools " in
        *' java '*)
            if [ -n "${JAVA_HOME:-}" ] && ! { chroot_tool_ready java && chroot_tool_ready javac; }; then
                printf 'JAVA_HOME 未指向完整 JDK，请先修正或取消该设置。\n'
                return 1
            fi ;;
    esac
    present= missing= packages=
    for tool in $tools; do
        if chroot_tool_ready "$tool" "$1"; then
            present="$present $tool"
            continue
        fi
        missing="$missing $tool"
        case "$PMGR:$tool" in
            *:rg) pkg=ripgrep ;;
            *:node) pkg=nodejs ;;
            apk:pip3) pkg=py3-pip ;;
            apt:pip3) pkg=python3-pip ;;
            apt:go) pkg=golang-go ;;
            apk:rustc) pkg=rust ;;
            apt:php) pkg=php-cli ;;
            *:java|*:javac) pkg=JDK ;;
            *) pkg=$tool ;;
        esac
        case " $packages " in *" $pkg "*) ;; *) packages="${packages:+$packages }$pkg" ;; esac
    done
    printf '\n已有工具（保留）：%s\n' "${present:- 无}"
    if [ -n "$missing" ]; then
        [ -n "$PMGR" ] || { printf '当前镜像不支持自动安装，请手动准备：%s\n' "$missing"; return 1; }
        printf '待补工具：%s\n包管理器：%s，软件包：%s\n' "$missing" "$PMGR" "$packages"
        case " $packages " in *' JDK '*) printf 'JDK 主版本：%s\n' "${JDK_EXACT:-优先 21，其次 17}" ;; esac
        chroot_confirm '使用当前软件源联网更新索引、安装上述包及其依赖并验证？' || return 2
    else
        chroot_confirm '所选命令均已存在，仅运行版本检查并确认完成？' || return 2
    fi
    for tool in $present; do
        if ! chroot_verify "$tool" "$1"; then
            printf '已有 %s 版本或运行状态不符合要求，请手动检查；未替换。\n' "$tool"
            return 1
        fi
    done
    if [ -n "$missing" ]; then
        chroot_package_state check || return 1
        case "$PMGR" in
            apk) apk update ;;
            apt) apt-get -o APT::Update::Error-Mode=any update ;;
        esac || { printf '更新索引失败，请检查 DNS、网络、系统时间和软件源；未继续安装。\n'; return 1; }
        scenario=$1
        set --
        for pkg in $packages; do
            if [ "$pkg" = JDK ]; then
                pkg=$(chroot_jdk_package) || { printf '软件源中未找到所需的完整 JDK。\n'; return 1; }
            fi
            set -- "$@" "$pkg"
        done
        case "$PMGR" in
            apk) apk add "$@" ;;
            apt) DEBIAN_FRONTEND=noninteractive apt-get install -y --no-upgrade --no-remove "$@" ;;
        esac || { printf '安装未完成。请检查可用空间、包管理器锁和依赖状态，必要时进入 r；不要删除锁文件。\n'; return 1; }
        chroot_package_state check || return 1
        hash -r 2>/dev/null || :
        for tool in $tools; do
            chroot_verify "$tool" "$scenario" || { printf '安装后 %s 仍不可用，请检查版本和路径。\n' "$tool"; return 1; }
        done
    fi
    return 0
)

install_light_runtimes() { chroot_install_packages "$1"; }

chroot_custom() {
    printf '附加工具（基础工具必选）：1 Node.js  2 Python  3 Java  4 Go  5 Rust  6 PHP\n'
    printf '输入编号，空格分隔；3:17 或 3:21 选择 JDK 主版本，回车取消：'
    IFS= read -r choices || return 2
    case "$choices" in ''|*[!0-9:\ ]*) return 2 ;; esac
    selected=
    for item in $choices; do
        case "$item" in
            1) name=node ;; 2) name=python ;; 3) name=java ;;
            3:17) name=java17 ;; 3:21) name=java21 ;;
            4) name=go ;; 5) name=rust ;; 6) name=php ;;
            *) return 2 ;;
        esac
        case "$name:$selected" in java*:*' java'*) printf '请只选一个 JDK 主版本。\n'; return 2 ;; esac
        case " $selected " in *" $name "*) ;; *) selected="$selected $name" ;; esac
    done
    [ -n "$selected" ] || return 2
    chroot_install_packages "$selected"
}

chroot_scenarios() {
    while :; do
        printf '\nCHROOT 环境安装 · %s\n' "${PMGR:-手动管理}"
        i=1
        for scenario in common base node python java go rust php; do
            printf '  %s. ' "$i"
            "scenario_name_$scenario"
            i=$((i + 1))
        done
        printf '  9. Android / Kotlin（JDK 17+、SDK 36、Build Tools 35.0.0）\n'
        printf '  c. 自选工具和 JDK 版本\n  m. 网络检测与软件源\n  r. 软件包检查与中断修复\n  s. 查看已有工具\n  0. 返回终端\n请选择：'
        IFS= read -r choice || return 2
        case "$choice" in
            1) install_scenario_common; return ;;
            2) install_scenario_base; return ;;
            3) install_scenario_node; return ;;
            4) install_scenario_python; return ;;
            5) install_scenario_java; return ;;
            6) install_scenario_go; return ;;
            7) install_scenario_rust; return ;;
            8) install_scenario_php; return ;;
            9) chroot_android_install; return ;;
            c|C) chroot_custom; return ;;
            m|M) chroot_mirror_menu ;;
            r|R) chroot_package_state repair || printf '未完成修复。请检查上方提示，不会自动重试安装。\n' ;;
            s|S)
                chroot_package_state check || :
                for tool in bash curl rg git node npm python3 pip3 java javac go rustc cargo php composer; do
                    if chroot_tool_ready "$tool"; then printf '  已找到 %s\n' "$tool"; else printf '  未找到 %s\n' "$tool"; fi
                done
                chroot_android_status ;;
            0|'') return 2 ;;
            *) printf '请选择菜单中的编号。\n' ;;
        esac
    done
}

chroot_first_run() {
    printf '\nCHROOT 首次环境准备 · 只影响当前实例\n'
    printf '  1. 自动安装依赖（bash、curl、ripgrep、git、Node.js/npm、Python 3/pip）\n'
    printf '  2. 环境安装（按场景、自选工具、网络检测与软件源）\n'
    printf '  3. 手动安装，不再提示\n  4. 退出，下次再提示\n请选择 [1-4]：'
    IFS= read -r choice || return 2
    case "$choice" in
        1) install_scenario_common ;;
        2) chroot_scenarios ;;
        3) chroot_confirm '缺少 rg、Git 或语言运行时会影响相应功能。确认自行安装且不再提示？' || return 2 ;;
        *) return 2 ;;
    esac
}

chroot_menu() {
    if ! chroot_has flock; then
        printf '缺少 flock，无法互斥准备环境，请先手动安装该工具。\n' >&2
        return 1
    fi
    if ! flock -n 9; then
        printf '无法取得环境安装锁。若已有终端在准备环境，请在该终端继续。\n' >&2
        return 2
    fi
    PMGR=
    if chroot_has apk; then PMGR=apk; elif chroot_has apt-get; then PMGR=apt; fi
    if [ "$1" = --first-run ]; then
        [ ! -d "$CHROOT_READY" ] || return 0
        chroot_first_run
    else
        chroot_scenarios
    fi
    case $? in
        0)
            if [ ! -d "$CHROOT_READY" ] && ! mkdir "$CHROOT_READY"; then
                printf '无法记录本实例的完成状态，下次将再次提示。\n' >&2
                return 1
            fi
            printf '已完成环境选择。需要补装时可运行 aicode。\n' ;;
        2) return 0 ;;
        *) printf '环境准备失败。请检查软件源、磁盘及上方提示，运行 aicode 重试。\n' >&2; return 1 ;;
    esac
}

chroot_entry() {
    if [ ! -t 0 ]; then
        [ "$1" = --first-run ] && return 0
        printf '请在交互式终端内运行 aicode。\n' >&2
        return 1
    fi
    [ "$1" != --first-run ] || [ ! -d "$CHROOT_READY" ] || return 0
    PATH=/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin chroot_menu "$1" 9< "$CHROOT_HOME"
}

chroot_gradle_groups() {
    group=0
    # for 固定原始参数序列，set -- 只收集当前组，保留空格、通配符和空参数。
    for arg in --next "$@" --next; do
        if [ "$arg" != --next ]; then
            set -- "$@" "$arg"
            continue
        fi
        if [ "$group" -gt 0 ]; then
            read -r started unused 2>/dev/null </proc/uptime || started=
            ./gradlew "$@"
            status=$?
            elapsed='?'
            if [ -n "$started" ] && read -r ended unused 2>/dev/null </proc/uptime; then
                elapsed=$(LC_ALL=C command -p awk -v a="$started" -v b="$ended" 'BEGIN {printf "%.2fs", b-a}') || elapsed='?'
            fi
            printf '[gradle %s] %s exit=%s\n' "$group" "$elapsed" "$status" >&2
            [ "$status" = 0 ] || return "$status"
        fi
        group=$((group + 1))
        set --
    done
}

chroot_gradle() {
    warm=no
    if [ "${1:-}" = --warm ]; then warm=yes; shift; fi
    has_args=no
    for arg in "$@" --next; do
        case "$arg" in
            --next) [ "$has_args" = yes ] || { printf '用法：aicode gradle [--warm] 任务及参数 [--next 任务及参数 ...]\n' >&2; return 2; }
                    has_args=no ;;
            --warm) printf '%s\n' '--warm 只能紧跟 aicode gradle。' >&2; return 2 ;;
            *) has_args=yes ;;
        esac
    done
    if [ "$warm" = yes ] && { [ ! -t 0 ] || [ ! -x /bin/bash ]; }; then
        printf '%s\n' '--warm 需要交互终端和 /bin/bash。' >&2
        return 2
    fi
    if [ ! -f ./gradlew ] || [ ! -x ./gradlew ]; then
        printf '请在包含可执行 ./gradlew 的可信项目根目录运行。\n' >&2
        return 126
    fi
    while :; do
        chroot_gradle_groups "$@" || return $?
        [ "$warm" = yes ] || return 0
        printf '输入 r 回车重复全部构建，q 退出（等待 5 分钟）：' >&2
        command -p env -i /bin/bash --noprofile --norc -c 'IFS= read -r -t 300 answer && [ "$answer" = r ]' || return 0
    done
}

case "${1:-}" in
    gradle) shift; chroot_gradle "$@" ;;
    --first-run)
        [ "$#" = 2 ] || exit 2
        first_shell=$2
        initial_path=$PATH
        trap 'trap - INT; exec 9<&-; PATH=$initial_path; printf "\\n"; exec "$first_shell" -i' INT
        chroot_entry --first-run
        trap - INT
        PATH=$initial_path
        chroot_android_env
        exec "$first_shell" -i ;;
    ''|--env) chroot_entry --env ;;
    *) printf '用法：aicode 或 aicode gradle [--warm] 任务及参数 [--next 任务及参数 ...]\n' >&2; exit 2 ;;
esac
