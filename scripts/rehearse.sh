#!/usr/bin/env bash
# Synthetic media only. Run one phase at a time with the dedicated debug APKs.
set -euo pipefail
if [[ $# != 3 ]]; then
    echo "Usage: $0 SERIAL seed|verify|export|restore|keep SCRATCH_DIRECTORY" >&2
    exit 2
fi
serial=$1
phase=$2
scratch=$3
pkg=dev.forgesworn.skative.rehearsal
tests=$pkg.test/dev.forgesworn.skative.rehearsal.OfflineRunner

device() { adb -s "$serial" "$@"; }
device shell pm list instrumentation "$pkg" | grep -Fq "instrumentation:$tests (target=$pkg)" || {
    echo "Install the isolated rehearsal app and test APKs first." >&2
    exit 1
}

run_test() {
    local result
    result=$(device shell am instrument -w -r -e class "$pkg.$1" "$tests" | tr -d '\r')
    if ! grep -Fq 'OK (1 test)' <<< "$result"; then
        printf '%s\n' "$result" >&2
        exit 1
    fi
    echo "Passed $1"
}

mkdir -p "$scratch"
archive=$scratch/transfer.zip
case "$phase" in
    seed)
        device shell run-as "$pkg" mkdir -p files
        hue=0
        for rider in a b c d; do
            video="$scratch/fixture-$rider.mp4"
            if [[ ! -f "$video" ]]; then
                ffmpeg -nostdin -loglevel error -f lavfi -i testsrc2=size=320x240:rate=24:duration=1 \
                    -vf "hue=h=$hue" -an -c:v libx264 -bf 0 -pix_fmt yuv420p -threads 1 -movflags faststart "$video"
            fi
            device shell -T "run-as $pkg sh -c 'cat > files/fixture-$rider.mp4'" < "$video"
            hue=$((hue + 85))
        done
        run_test RiderFixtureTest#seedTwoRiders
        run_test RiderFixtureTest#verifyTwoRiders
        ;;
    verify) run_test RiderFixtureTest#verifyTwoRiders ;;
    export)
        [[ ! -e "$archive" ]] || { echo "Use a fresh scratch directory." >&2; exit 1; }
        run_test TransferTest#export
        device exec-out run-as "$pkg" cat files/transfer.zip > "$archive"
        unzip -tq "$archive"
        sha256sum "$archive"
        ;;
    restore)
        unzip -tq "$archive"
        device shell -T "run-as $pkg sh -c 'cat > files/transfer.zip'" < "$archive"
        cmp "$archive" <(device exec-out run-as "$pkg" cat files/transfer.zip)
        run_test TransferTest#restore
        run_test TransferTest#repeatAfterRestart
        ;;
    keep)
        run_test InterruptedKeepTest#stopAfterMux
        run_test InterruptedKeepTest#recoverOnNextStart
        ;;
    *) echo "Unknown phase: $phase" >&2; exit 2 ;;
esac
