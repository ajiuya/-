package com.aicode.feature.agent.domain.container.chroot

import com.aicode.feature.agent.domain.container.ChrootInstance

internal fun chrootGradleAccessCommand(instance: ChrootInstance, uid: Int, home: ChrootFileIdentity): List<String> {
    require(uid >= 10_000)
    return listOf("/bin/sh", "-c", GRADLE_ACCESS_SCRIPT, "ajiu-gradle-home", uid.toString(),
        "${home.device}:${home.inode}", instance.homeMarker().trimEnd('\n'))
}

private val GRADLE_ACCESS_SCRIPT = """
    set -eu
    export PATH=/usr/bin:/bin LC_ALL=C
    uid=${'$'}1
    home_id=${'$'}2
    marker=${'$'}3
    metadata() { stat -Lc '%d:%i:%u:%g:%h:%s' "${'$'}1"; }
    same_entry() {
        [ ! -L "${'$'}1" ] && [ "${'$'}(metadata "${'$'}1")" = "${'$'}(metadata "${'$'}2")" ]
    }
    exec 9</root
    home=/proc/self/fd/9
    [ "${'$'}(stat -Lc '%d:%i:%u:%g' "${'$'}home")" = "${'$'}home_id:${'$'}uid:${'$'}uid" ]
    [ -f "${'$'}home/.instance" ] && [ ! -L "${'$'}home/.instance" ] || exit 1
    exec 7<"${'$'}home/.instance"
    same_entry "${'$'}home/.instance" /proc/self/fd/7
    [ "${'$'}(stat -Lc '%u:%h:%s' /proc/self/fd/7)" = "${'$'}uid:1:${'$'}(( ${'$'}{#marker} + 1 ))" ]
    [ "${'$'}(cat <&7)" = "${'$'}marker" ]
    repair() (
        path=${'$'}1
        type=${'$'}2
        [ ! -L "${'$'}path" ] || exit 1
        [ -e "${'$'}path" ] || exit 0
        if [ "${'$'}type" = dir ]; then [ -d "${'$'}path" ]; else [ -f "${'$'}path" ]; fi
        exec 8<"${'$'}path"
        fd=/proc/self/fd/8
        same_entry "${'$'}path" "${'$'}fd"
        if [ "${'$'}type" = file ]; then [ -f "${'$'}fd" ] && [ "${'$'}(stat -Lc %h "${'$'}fd")" = 1 ] || exit 1; else [ -d "${'$'}fd" ]; fi
        [ "${'$'}(stat -Lc %d "${'$'}fd")" = "${'$'}{home_id%:*}" ]
        case ${'$'}(stat -Lc '%u:%g' "${'$'}fd") in
            "${'$'}uid:${'$'}uid") ;;
            0:0) chown "${'$'}uid:${'$'}uid" "${'$'}fd" ;;
            *) exit 1 ;;
        esac
        same_entry "${'$'}path" "${'$'}fd"
        if [ "${'$'}type" = dir ]; then
            cd -P "${'$'}fd"
            if [ "${'$'}path" = "${'$'}home/.gradle" ]; then
                repair ./gradle.properties file
                repair ./init.d dir
            else
                repair ./ajiu-mobile-build.gradle file
            fi
        fi
    )
    repair "${'$'}home/.gradle" dir
""".trimIndent()
