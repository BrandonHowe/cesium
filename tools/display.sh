#!/usr/bin/env bash
set -euo pipefail
# Executed only inside the test process's private mount and network namespaces.
[[ $(readlink /proc/self/ns/mnt) != "$(readlink /proc/1/ns/mnt)" ]]
mount -t tmpfs -o mode=1777,size=64m tmpfs /tmp
mkdir -m 1777 /tmp/.X11-unix
ip link set lo up
displayfile="$TMPDIR/display"
unset DISPLAY WAYLAND_DISPLAY
cleanup_display() {
    if [[ -n "${server:-}" ]]; then
        kill "$server" 2>/dev/null || true
        wait "$server" || true
    fi
    if [[ -n "${compositor:-}" ]]; then
        kill "$compositor" 2>/dev/null || true
        wait "$compositor" || true
    fi
}
trap cleanup_display EXIT
if [[ -n "${NT_WESTON:-}" ]]; then
    export WAYLAND_DISPLAY=terrain-headless
    "$NT_WESTON" --backend=headless --renderer=gl --shell=kiosk --socket="$WAYLAND_DISPLAY" \
        --idle-time=0 --no-config --width="$NT_WIDTH" --height="$NT_HEIGHT" --refresh-rate=240000 &
    compositor=$!
    for _ in {1..160}; do
        [[ -S "$XDG_RUNTIME_DIR/$WAYLAND_DISPLAY" ]] && break
        kill -0 "$compositor" || exit 1
        sleep 0.05
    done
    [[ -S "$XDG_RUNTIME_DIR/$WAYLAND_DISPLAY" ]]
    Xwayland -displayfd 3 -geometry "${NT_WIDTH}x${NT_HEIGHT}" -nolisten tcp -noreset 3>"$displayfile" &
    server=$!
else
    Xvfb -displayfd 3 -screen 0 800x600x24 -nolisten tcp -noreset 3>"$displayfile" &
    server=$!
fi
for _ in {1..160}; do
    [[ -s "$displayfile" ]] && break
    kill -0 "$server" || exit 1
    sleep 0.05
done
read -r number <"$displayfile"
[[ "$number" =~ ^[0-9]+$ ]]
export DISPLAY=":$number"
# Keep the compositor and X server on their normal Mesa settings.
if [[ "${NT_SINGLE_GL:-}" == 1 ]]; then export mesa_glthread=false; fi
timeout --kill-after=10s "${NT_TIMEOUT:-360}s" "$@"
