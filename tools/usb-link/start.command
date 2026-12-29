#!/bin/bash
# Mirror to the tablet over its USB cable. Asks for the Mac password, because it adds a network interface.
cd "$(dirname "$0")" || exit 1
ADB="$HOME/Library/Android/sdk/platform-tools/adb"
[ -x "$ADB" ] || ADB=$(command -v adb) || { echo "adb not found"; exit 1; }
[ usb-link -nt usb-link.c ] || clang -O2 -o usb-link usb-link.c -framework IOKit -framework CoreFoundation || exit 1

[ "$("$ADB" -d get-state 2>/dev/null)" = device ] || { echo "Tablet not found. Plug it in, unlock it and allow USB debugging."; exit 1; }
address() { "$ADB" -d shell 'ip -4 -o addr show rndis0 2>/dev/null' 2>/dev/null | sed -nE 's/.*inet ([0-9.]+)\/.*/\1/p' | head -1; }
ip=$(address)
if [ -z "$ip" ]; then
    echo "Turning on USB networking on the tablet..."
    "$ADB" -d shell svc usb setFunctions rndis
    for _ in $(seq 20); do sleep 1; ip=$(address); [ -n "$ip" ] && break; done
fi
[ -n "$ip" ] || { echo "The tablet did not turn on USB networking"; exit 1; }
last=10; [ "${ip##*.}" = 10 ] && last=11
echo "Tablet is $ip. Enter your Mac password if asked."
exec sudo ./usb-link run "$ip" "${ip%.*}.$last"
