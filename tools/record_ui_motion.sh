#!/usr/bin/env bash
# Captures the foreground app's built-in frame results. Sends no input events.
set -eu
label=${1:-trial}
seconds=${2:-25}
case "$label" in ''|*[!a-zA-Z0-9_-]*) echo "Nama pengujian tidak valid" >&2; exit 1;; esac
case "$seconds" in ''|*[!0-9]*) exit 1;; esac
if [ "$seconds" -lt 5 ] || [ "$seconds" -gt 180 ]; then
    echo "Gunakan durasi 5 sampai 180 detik" >&2
    exit 1
fi
app=com.foxygen.manager
adb get-state >/dev/null
get_pid() { adb shell pidof "$app" | tr -d '\r'; }
initial=$(get_pid)
if [ -z "$initial" ]; then
    echo "Buka fOxygen dan pastikan ADB terhubung ke satu perangkat." >&2
    exit 1
fi
out=$(mktemp -d "./motion-$label-XXXXXXXX")
echo "Mulai dalam 5 detik. Pindah ke fOxygen dan gunakan floating pill serta Settings selama $seconds detik."
sleep 5
adb shell dumpsys gfxinfo "$app" reset >/dev/null
sleep "$seconds"
adb shell dumpsys gfxinfo "$app" > "$out/summary.txt"
adb shell dumpsys gfxinfo "$app" framestats > "$out/frames.txt"
if [ "$initial" != "$(get_pid)" ]; then
    echo "Proses berubah selama pengujian. Ulangi pengukuran." >&2
    exit 1
fi
echo "Hasil tersimpan di $out"
grep -iE 'total frames rendered|janky frames|percentile' "$out/summary.txt" || \
    echo "Periksa summary.txt untuk format laporan perangkat ini."
