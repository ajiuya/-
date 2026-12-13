#!/bin/sh

_chroot_android_path() {
    case "$1" in
        *:*|*[[:cntrl:]]*|*/../*|*/..|*/./*|*/.|/) return 1 ;;
        /*) return 0 ;;
        *) return 1 ;;
    esac
}

_chroot_android_executable() {
    [ -f "$1" ] && [ -s "$1" ] && [ -x "$1" ]
}

_chroot_android_property() {
    [ -f "$1/source.properties" ] &&
        command -p awk -F '[[:space:]]*=[[:space:]]*' -v key="$2" -v value="$3" '
            $1 == key { count++; valid = NF == 2 && $2 ~ ("^" value "[[:space:]]*$") }
            END { exit !(count == 1 && valid) }
        ' "$1/source.properties"
}

_chroot_android_ready() {
    _chroot_android_executable "$1/cmdline-tools/latest/bin/sdkmanager" &&
    _chroot_android_executable "$1/platform-tools/adb" &&
    _chroot_android_executable "$1/build-tools/35.0.0/aapt2" &&
    [ -f "$1/platforms/android-36/android.jar" ] && [ -s "$1/platforms/android-36/android.jar" ] &&
    _chroot_android_property "$1/platforms/android-36" AndroidVersion.ApiLevel 36 &&
    _chroot_android_property "$1/build-tools/35.0.0" Pkg.Revision '35[.]0[.]0' &&
    _chroot_android_property "$1/platform-tools" Pkg.Revision '[0-9]+([.][0-9]+)*' &&
    _chroot_android_property "$1/cmdline-tools/latest" Pkg.Revision '[0-9]+([.][0-9]+)*'
}

_chroot_android_sdk() (
    sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
    [ "$sdk" = "${ANDROID_SDK_ROOT:-$sdk}" ] || return 1
    if [ -z "$sdk" ]; then
        _chroot_android_path "${CHROOT_HOME:-}" || return 1
        for dir in "$CHROOT_HOME/android/sdk" "/opt/android-sdk"; do
            if [ -e "$dir" ] || [ -L "$dir" ]; then
                [ -z "$sdk" ] || return 1
                sdk=$dir
            fi
        done
        [ -n "$sdk" ] || return 0
    fi
    _chroot_android_path "$sdk" && _chroot_android_ready "$sdk" || return 1
    printf '%s\n' "$sdk"
)

_chroot_android_jdk() (
    jdk=${JAVA_HOME:-}
    if [ -z "$jdk" ]; then
        runtime=$(PATH=${CHROOT_TOOL_PATH:-$PATH} command -v java) || runtime=
        if ! compiler=$(PATH=${CHROOT_TOOL_PATH:-$PATH} command -v javac); then
            [ -z "$runtime" ] || return 1
            return 0
        fi
        _chroot_android_path "$compiler" || return 1
        compiler=$(command -p readlink -f "$compiler") || return 1
        case "$compiler" in */bin/javac) jdk=${compiler%/bin/javac} ;; *) return 1 ;; esac
        _chroot_android_path "$runtime" &&
            [ "$(command -p readlink -f "$runtime")" = "$jdk/bin/java" ] || return 1
    fi
    _chroot_android_path "$jdk" && _chroot_android_executable "$jdk/bin/java" &&
    _chroot_android_executable "$jdk/bin/javac" && [ -f "$jdk/release" ] || return 1
    major=$(command -p sed -nE 's/^JAVA_VERSION="([0-9]+)([-.+][^"]+)?"$/\1/p' "$jdk/release") || return 1
    [ -n "$major" ] && [ "$major" -ge 17 ] || return 1
    if [ "${1:-}" = verify ]; then
        java=$(command env -i PATH="$PATH" "$jdk/bin/java" -version </dev/null 2>&1) &&
        javac=$(command env -i PATH="$PATH" "$jdk/bin/javac" -version </dev/null 2>&1) &&
        printf '%s\n' "$java" | command -p grep -Eq "^(openjdk|java) version \"$major([-+. ]|\")" &&
        printf '%s\n' "$javac" | command -p grep -Eq "^javac $major([-+.]|$)" || return 1
    fi
    printf '%s\n' "$jdk"
)

_chroot_android_prepend() {
    case ":${PATH-}:" in *":$1:"*) ;; *) PATH=$1${PATH:+:$PATH} ;; esac
}

chroot_android_env() {
    set -- "$(_chroot_android_sdk 2>/dev/null)"
    [ -n "$1" ] || return 0
    set -- "$1" "$(_chroot_android_jdk 2>/dev/null)"
    [ -n "$2" ] || return 0
    : "${ANDROID_HOME:=$1}" "${ANDROID_SDK_ROOT:=$1}" "${JAVA_HOME:=$2}"
    _chroot_android_prepend "$1/build-tools/35.0.0"
    _chroot_android_prepend "$1/platform-tools"
    _chroot_android_prepend "$1/cmdline-tools/latest/bin"
    _chroot_android_prepend "$2/bin"
    export ANDROID_HOME ANDROID_SDK_ROOT JAVA_HOME PATH
}

chroot_android_status() {
    set -- "$(_chroot_android_sdk 2>/dev/null)" "$(_chroot_android_jdk 2>/dev/null)"
    if [ -n "$1" ] && [ -n "$2" ]; then
        printf 'Android SDK 36 / Build Tools 35.0.0：%s，JDK：%s（仅检查文件及元数据）\n' "$1" "$2"
    else
        printf '%s\n' 'Android：未找到完整且无冲突的 SDK 36 / Build Tools 35.0.0 与 JDK 17+。'
    fi
}

_chroot_android_proxy() {
    android_proxy=
    for endpoint in "${HTTPS_PROXY-}" "${https_proxy-}" "${HTTP_PROXY-}" "${http_proxy-}" "${ALL_PROXY-}" "${all_proxy-}"; do
        [ -n "$endpoint" ] || continue
        [ -z "$android_proxy" ] || [ "$android_proxy" = "$endpoint" ] || return 1
        android_proxy=$endpoint
    done
    case "$android_proxy" in
        '') return 0 ;;
        http://*:*) android_proxy_type=http ;;
        socks5h://*:*|socks5://*:*) android_proxy_type=socks ;;
        *) return 1 ;;
    esac
    authority=${android_proxy#*://}
    android_proxy_host=${authority%:*}
    android_proxy_port=${authority##*:}
    case "$android_proxy_host" in ''|[-.]*|*[-.]|*..*|*[!a-zA-Z0-9.-]*) return 1 ;; esac
    case "$android_proxy_port" in ''|0*|*[!0-9]*|??????*) return 1 ;; esac
    [ "$android_proxy_port" -le 65535 ] || return 1
    for exceptions in "${NO_PROXY-}" "${no_proxy-}"; do
        while [ -n "$exceptions" ]; do
            case "${exceptions%%,*}" in
                localhost|127.0.0.1|::1|10.0.0.0/8|172.16.0.0/12|192.168.0.0/16) ;;
                *) return 1 ;;
            esac
            case "$exceptions" in *,*) exceptions=${exceptions#*,} ;; *) break ;; esac
        done
    done
}

_chroot_android_download() {
    [ -z "$android_proxy" ] || set -- --proxy "$android_proxy" "$@"
    command env -i PATH="$PATH" curl -q --proto '=https' --proto-redir '=https' -fL --connect-timeout 30 "$@"
}

_chroot_android_unpack() (
    zip=$2/$3.zip
    _chroot_android_download -o "$zip" "$1" || return 1
    case "$3" in
        clt)
            # Google SDK 仓库索引为 Linux 13114758 发布的是长度与 SHA-1，固定两项，不从下载结果获取预期值。
            expected=5fdcc763663eefb86a5b8879697aa6088b041e70
            size=$(command wc -c < "$zip") && [ "$size" -eq 164760899 ] || {
                printf '%s\n' 'Google 命令行工具归档长度校验失败。'; return 1
            }
            digest=$(command sha1sum < "$zip") || return 1 ;;
        arm)
            expected=db1cea2c4454d5f9c5a802646b2d1cf560b4ee7badbe23e51ab8e1881bb50fc2
            digest=$(command sha256sum < "$zip") || return 1 ;;
        *) return 1 ;;
    esac
    [ "${digest%% *}" = "$expected" ] || { printf '归档校验失败：%s\n' "$1"; return 1; }
    command env -i PATH="$PATH" unzip -q "$zip" -d "$2/$3"
)

_chroot_android_arm() (
    _chroot_android_unpack "$1" "$2" arm || return 1
    for required in "$2/arm/build-tools/aapt2" "$2/arm/platform-tools/adb"; do
        [ -f "$required" ] && [ -s "$required" ] && [ ! -L "$required" ] || return 1
    done
    for tool in aapt aapt2 aidl dexdump split-select zipalign adb fastboot; do
        case "$tool" in
            adb|fastboot) src=platform-tools; dest=platform-tools ;;
            *) src=build-tools; dest=build-tools/35.0.0 ;;
        esac
        [ -f "$2/arm/$src/$tool" ] || continue
        [ ! -L "$2/sdk/$dest/$tool" ] && command cp "$2/arm/$src/$tool" "$2/sdk/$dest/$tool" &&
            command chmod 755 "$2/sdk/$dest/$tool" || return 1
    done
)

_chroot_android_check() {
    _chroot_android_ready "$1" &&
        version=$(command env -i PATH="$PATH" "$1/build-tools/35.0.0/aapt2" version </dev/null 2>&1) &&
        [ -n "$version" ] || {
        printf '%s\n' 'Android SDK 元数据不完整或 aapt2 version 运行失败，不覆盖既有 SDK。'
        return 1
    }
}

_chroot_android_empty_target() {
    [ ! -L "$CHROOT_HOME/android" ] &&
    { [ ! -e "$CHROOT_HOME/android" ] || [ -d "$CHROOT_HOME/android" ]; } &&
    [ ! -e "$CHROOT_HOME/android/sdk" ] && [ ! -L "$CHROOT_HOME/android/sdk" ] &&
    [ ! -e "/opt/android-sdk" ] && [ ! -L "/opt/android-sdk" ]
}

_chroot_android_create() (
    umask 077
    _chroot_android_empty_target && command mkdir -p "$CHROOT_HOME/android" &&
        cd -P "$CHROOT_HOME/android" && [ "$(pwd -P)" = "$CHROOT_HOME/android" ] || return 1
    tmp=$(command mktemp -d .sdk.XXXXXX) || return 1
    case "$tmp" in *[!a-zA-Z0-9.]*) return 1 ;; .sdk.??????) ;; *) return 1 ;; esac
    # 终端在 Ctrl+C 后关闭时会再发 HUP，不能让第二个信号打断暂存清理。
    trap 'trap "" HUP INT TERM; command rm -rf "./$tmp"' 0
    trap 'exit 2' HUP INT TERM
    stage=$CHROOT_HOME/android/$tmp
    sdk=$stage/sdk
    _chroot_android_unpack "$1" "$stage" clt &&
        command mkdir -p "$sdk/cmdline-tools" &&
        command mv "$stage/clt/cmdline-tools" "$sdk/cmdline-tools/latest" || return 1
    printf '%s\n' '请阅读 sdkmanager 显示的 Android SDK 许可并自行决定是否接受。'
    arm_url=$2
    java_home=$3
    set -- "--sdk_root=$sdk" --install 'platforms;android-36' 'build-tools;35.0.0' platform-tools
    if [ -n "$android_proxy" ]; then
        set -- "--proxy=$android_proxy_type" "--proxy_host=$android_proxy_host" "--proxy_port=$android_proxy_port" "$@"
    fi
    command env -i PATH="$PATH" HOME="$stage" TMPDIR="$stage" JAVA_HOME="$java_home" ANDROID_USER_HOME="$stage/.android" \
        ANDROID_HOME="$sdk" ANDROID_SDK_ROOT="$sdk" "$sdk/cmdline-tools/latest/bin/sdkmanager" "$@" || return 1
    if [ ! -s "$sdk/licenses/android-sdk-license" ]; then
        printf '%s\n' '未确认 Android SDK 许可，已取消。'
        return 2
    fi
    _chroot_android_ready "$sdk" || return 1
    if [ -n "$arm_url" ]; then _chroot_android_arm "$arm_url" "$stage" || return 1; fi
    _chroot_android_check "$sdk" && _chroot_android_empty_target &&
        command mv -nT "$sdk" sdk && [ ! -e "$sdk" ] || return 1
)

chroot_android_install() (
    set +x
    _chroot_android_proxy || {
        printf '%s\n' '代理配置冲突、含凭据或存在不支持的地址、协议或绕过规则。请使用单个无凭据的 HTTP 或 SOCKS5 代理；已停止，未改为直连。'
        return 1
    }
    _chroot_android_path "${CHROOT_HOME:-}" && [ -d "$CHROOT_HOME" ] && [ ! -L "$CHROOT_HOME" ] || return 1
    sdk=$(_chroot_android_sdk) || {
        printf '%s\n' '既有 Android SDK 路径冲突或组件、元数据不完整。请核对 ANDROID_HOME / ANDROID_SDK_ROOT，不覆盖原目录。'
        return 1
    }
    jdk=$(_chroot_android_jdk) || {
        printf '%s\n' '既有 JDK 不完整、版本低于 17 或路径冲突。请核对 JAVA_HOME 与 PATH，不替换原 JDK。'
        return 1
    }
    printf '%s\n' 'Android：检查 JDK 17+、curl、unzip、bash 和基础工具；缺少依赖时另行确认安装。'
    if [ -n "$sdk" ]; then
        printf '复用 Android SDK 36 / Build Tools 35.0.0：%s，只验证 aapt2 version，不替换组件。\n' "$sdk"
    else
        _chroot_android_empty_target || { printf '%s\n' 'Android 目标路径冲突，不覆盖原目录。'; return 1; }
        clt=https://dl.google.com/android/repository/commandlinetools-linux-13114758_latest.zip
        case "$(command uname -m)" in
            aarch64|arm64) arm=https://github.com/lzhiyong/android-sdk-tools/releases/download/35.0.2/android-sdk-tools-static-aarch64.zip ;;
            x86_64) arm= ;;
            *) printf '%s\n' '不支持此 CPU 架构。'; return 1 ;;
        esac
        printf '新建 %s/android/sdk：Google Android SDK API 36、Build Tools 35.0.0、platform-tools。\n' "$CHROOT_HOME"
        printf 'Google 命令行工具：%s\n' "$clt"
        if [ -n "$arm" ]; then printf 'GitHub 社区 ARM64 原生工具（第三方许可）：%s\n' "$arm"; fi
        printf '%s\n' '请先审阅 Google Android SDK 许可及所列工具的适用条款。SDK 组件由 sdkmanager 另行交互确认。下载需联网并占用较大空间。'
    fi
    chroot_confirm '同意上述计划及适用许可并继续？' || return 2
    unset ENV BASH_ENV CDPATH JAVA_TOOL_OPTIONS JDK_JAVA_OPTIONS _JAVA_OPTIONS JDK_JAVAC_OPTIONS
    if [ -n "$jdk" ]; then : "${JAVA_HOME:=$jdk}"; fi
    chroot_install_packages android || { case $? in 2) return 2 ;; *) return 1 ;; esac; }
    jdk=$(_chroot_android_jdk verify) && [ -n "$jdk" ] || { printf '%s\n' '未找到可运行且版本一致的 JDK 17+。'; return 1; }
    if [ -n "$sdk" ]; then
        _chroot_android_check "$sdk" || return 1
    else
        trap 'exit 2' HUP INT TERM
        _chroot_android_create "$clt" "$arm" "$jdk" || {
            [ "$?" = 2 ] && return 2
            printf '%s\n' 'Android SDK 安装失败，请检查网络、空间、组件完整性与目标路径；不覆盖既有内容。'
            return 1
        }
        sdk=$CHROOT_HOME/android/sdk
    fi
    printf 'Android SDK 36 / Build Tools 35.0.0 已验证：%s。请新开终端。\n' "$sdk"
)
