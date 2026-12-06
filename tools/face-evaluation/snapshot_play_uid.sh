#!/usr/bin/env bash
# 評価アプリと GMS の UID、同時点の netstats 履歴を非公開の場所に保存する。
set -euo pipefail
if [[ $# != 3 || ! $2 =~ ^[0-9]+$ ]]; then
    echo "Usage: $0 ADB_SERIAL ANDROID_USER NEW_SNAPSHOT_DIR" >&2
    exit 2
fi
device=(adb -s "$1")
user=$2
out=$3
umask 077
mkdir -- "$out"

for package in org.cinematic.evaluation.mlkitplay com.google.android.gms; do
    packages=$("${device[@]}" shell pm list packages -U --user "$user" "$package" | tr -d '\r')
    uid=$(awk -v package="package:$package" '
        $1 == package && $2 ~ /^uid:[0-9]+$/ { sub(/^uid:/, "", $2); print $2 }
    ' <<< "$packages")
    if [[ ! $uid =~ ^[0-9]+$ ]]; then
        echo "Cannot resolve UID for $package" >&2
        exit 1
    fi
    printf '%s\t%s\n' "$package" "$uid" >> "$out/uids.tsv"
done

date -u +%FT%TZ > "$out/poll-start-utc.txt"
"${device[@]}" shell dumpsys netstats --poll > "$out/poll.txt"
if ! grep -q '^Forced poll' "$out/poll.txt"; then
    echo "netstats poll unavailable" >&2
    exit 1
fi
"${device[@]}" shell dumpsys netstats --full --uid > "$out/netstats.txt"
if ! grep -q '^[[:space:]]*UID stats:' "$out/netstats.txt"; then
    echo "netstats UID history unavailable" >&2
    exit 1
fi
date -u +%FT%TZ > "$out/snapshot-end-utc.txt"
