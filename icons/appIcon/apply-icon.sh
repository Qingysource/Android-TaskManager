#!/usr/bin/env bash
set -euo pipefail

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SETNAME="${1:-custom}"

case "$SETNAME" in
    adaptive) SETNAME=custom ;;
    custom|google) ;;
    *)
        echo "Unknown set: $SETNAME" >&2
        echo "Usage: bash apply-icon.sh [custom|adaptive|google]" >&2
        echo "  adaptive is an alias of custom" >&2
        exit 2
        ;;
esac

if [ ! -d "$DIR/$SETNAME/res" ]; then
    echo "Missing icon set: $DIR/$SETNAME/res" >&2
    exit 1
fi

if [ ! -f "$DIR/$SETNAME/res/drawable/ic_stat_taskmanager.xml" ]; then
    echo "Missing notification small icon: $DIR/$SETNAME/res/drawable/ic_stat_taskmanager.xml" >&2
    exit 1
fi

TARGET="$DIR/../../app/src/main/res"
echo "Applying $SETNAME icon set (launcher + notification) to $TARGET ..."
cp -a "$DIR/$SETNAME/res/." "$TARGET/"

echo "Done. Rebuild with: ./gradlew :app:assembleDebug"
echo "If the launcher still shows the old icon, clear its cache or reboot."
