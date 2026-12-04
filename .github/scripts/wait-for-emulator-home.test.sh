#!/usr/bin/env bash
set -eu

fallback=com.android.settings/.FallbackHome
launcher=com.google.android.apps.nexuslauncher/.NexusLauncherActivity
launcher_focus='mCurrentFocus=Window{456 u0 com.google.android.apps.nexuslauncher/com.google.android.apps.nexuslauncher.NexusLauncherActivity}'
launcher_anr='mCurrentFocus=Window{789 u0 Application Not Responding: com.google.android.apps.nexuslauncher}'
fallback_focus='mCurrentFocus=Window{123 u0 com.android.settings/com.android.settings.FallbackHome}'

check_home_transition() (
    local expected_restarts=$1
    shift
    local focus_by_poll=("$@")
    local poll=0
    local restarts=0

    sleep() { poll=$((poll + 1)); }
    adb() {
        case "$*" in
            "shell cmd package resolve-activity "*)
                if [[ $poll == 0 ]]; then echo "$fallback"; else echo "$launcher"; fi
                ;;
            "shell dumpsys window displays")
                echo "${focus_by_poll[$poll]}"
                ;;
            "shell am start -S -W -a android.intent.action.MAIN -c android.intent.category.HOME -n $launcher")
                restarts=$((restarts + 1))
                ;;
            *)
                echo "Unexpected adb command: $*" >&2
                return 1
                ;;
        esac
    }

    source "$(dirname "$0")/wait-for-emulator-home.sh"
    if (( poll != ${#focus_by_poll[@]} - 1 || restarts != expected_restarts )); then
        echo "Expected ${#focus_by_poll[@]} focus checks and $expected_restarts launcher restarts, observed $((poll + 1)) and $restarts" >&2
        exit 1
    fi
)

check_home_transition 1 "$fallback_focus" "$launcher_focus" "$launcher_anr" \
    "$launcher_focus" "$launcher_focus" "$launcher_focus"
check_home_transition 0 "$fallback_focus" "$launcher_focus" "$launcher_focus" "$launcher_focus"
