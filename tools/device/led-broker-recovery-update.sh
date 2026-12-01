#!/bin/sh
# Update the broker/LED restart contract and NCC binary without touching stock services.
set -eu
umask 077
BASE=/overlay/owner-apps/np1-control
UNIT=/etc/systemd/system/np1-control-broker.service
STAGE=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
test "$(id -u)" = 0
. "$STAGE/tools/update-lock.sh"
cd "$STAGE"
sha256sum -c SHA256SUMS >/dev/null
# The vendor adb push implementation does not preserve executable mode bits.
# Set it only after authenticating the staged bytes above.
chmod 0755 bin/ncc
test -x bin/ncc
test -f systemd/np1-control-broker.service
bin/ncc --mode self-test

NCC_UID=$(id -u ncc)
RESOLVED=/tmp/ncc-broker-unit.$$
sed "s/@NCC_UID@/$NCC_UID/g" systemd/np1-control-broker.service > "$RESOLVED"
grep -Fxq 'RuntimeDirectoryPreserve=restart' "$RESOLVED"
grep -Fxq 'MemoryLimit=256M' "$RESOLVED"
grep -Fxq "ExecStart=/run/np1-control/ncc --mode broker --worker-uid $NCC_UID" "$RESOLVED"

BACKUP="$BASE/recovery/led-broker-$(date -u +%Y%m%dT%H%M%SZ)"
mkdir -m 0700 "$BACKUP"
cp -p "$BASE/bin/ncc" "$BACKUP/ncc"
cp -p "$UNIT" "$BACKUP/np1-control-broker.service"

capture(){
    systemctl show np1-control-ap.service np1-control-modem.service np1-control-native.service np1-control-plate.service \
        -p Id -p MainPID -p InvocationID -p ActiveState -p SubState
    systemctl show app-@Communication.service app-@DriveRec.service app-@ImageRecog.service app-@Voice.service qmmf-server.service \
        -p Id -p MainPID -p InvocationID -p ActiveState -p SubState
}
capture > "$BACKUP/workers-before.txt"

LED_WAS_ACTIVE=0
if systemctl is-active --quiet np1-control-led.service; then LED_WAS_ACTIVE=1; fi
revision=$(sed -n 's/^[[:space:]]*"revision"[[:space:]]*:[[:space:]]*\([0-9][0-9]*\).*/\1/p' "$BASE/private/led/config.json" | head -n 1)
test -n "$revision"
mkdir -p /run/np1-control
idle=/run/np1-control/.led-notification-idle.$$
printf '{"revision":%s}\n' "$revision" > "$idle"
chmod 0600 "$idle"
mv -f "$idle" /run/np1-control/led-notification-idle.json

COMPLETED=0
restore_led(){
    if test "$LED_WAS_ACTIVE" = 1; then
        systemctl restart np1-control-led.service
    fi
}
finish(){
    result=$?
    trap - 0
    rm -f "$RESOLVED" "$idle"
    if test "$COMPLETED" != 1; then
        cp "$BACKUP/ncc" "$BASE/bin/ncc.rollback"
        chmod 0755 "$BASE/bin/ncc.rollback"
        mv -f "$BASE/bin/ncc.rollback" "$BASE/bin/ncc"
        cp "$BACKUP/np1-control-broker.service" "$UNIT.rollback"
        chmod 0644 "$UNIT.rollback"
        mv -f "$UNIT.rollback" "$UNIT"
        systemctl daemon-reload || result=1
        systemctl restart np1-control-broker.service np1-control.service np1-control-ota-guard.service || result=1
        restore_led || result=1
        echo 'Broker/LED recovery update failed; previous binary and unit restored' >&2
    fi
    exit "$result"
}
trap finish 0

cp bin/ncc "$BASE/bin/ncc.recovery-new"
chmod 0755 "$BASE/bin/ncc.recovery-new"
mv -f "$BASE/bin/ncc.recovery-new" "$BASE/bin/ncc"
cp "$RESOLVED" "$UNIT.new"
chmod 0644 "$UNIT.new"
mv -f "$UNIT.new" "$UNIT"
systemctl daemon-reload
systemctl restart np1-control-broker.service
systemctl restart np1-control.service
systemctl restart np1-control-ota-guard.service
restore_led

test "$(systemctl show np1-control-broker.service -p RuntimeDirectoryPreserve --value)" = restart
test "$(systemctl show np1-control-broker.service -p MemoryLimit --value)" = 268435456
systemctl is-active --quiet np1-control-broker.service
systemctl is-active --quiet np1-control.service
systemctl is-active --quiet np1-control-ota-guard.service
if test "$LED_WAS_ACTIVE" = 1; then
    for i in 1 2 3 4 5 6 7 8 9 10; do
        grep -Eq '"mode"[[:space:]]*:[[:space:]]*"off"' /run/np1-control/led-state.json && \
        grep -Eq '"notificationIdle"[[:space:]]*:[[:space:]]*true' /run/np1-control/led-state.json && break
        sleep 1
    done
    grep -Eq '"mode"[[:space:]]*:[[:space:]]*"off"' /run/np1-control/led-state.json
    grep -Eq '"notificationIdle"[[:space:]]*:[[:space:]]*true' /run/np1-control/led-state.json
fi
sh tools/verify.sh
capture > "$BACKUP/workers-after.txt"
cmp "$BACKUP/workers-before.txt" "$BACKUP/workers-after.txt"
COMPLETED=1
echo 'Broker memory/restart contract and LED notification blackout updated; stock services preserved'
