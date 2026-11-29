#!/system/bin/sh
# Native Android fallback for exactly one build. It never enables a faster CPU.
pid="$1"
marker="$2"
status="$3"
low_memory_samples=0
previous_reason=''

owned_build() {
    [ -r "/proc/$pid/cmdline" ] &&
    tr '\000' '\n' <"/proc/$pid/cmdline" |
        grep -Fxq -- "-XX:ErrorFile=/tmp/aicode-phone-$marker-%p.log"
}

while owned_build; do
    available=$(awk '/^MemAvailable:/ {print int($2/1024); exit}' /proc/meminfo)
    battery=$(cat /sys/class/power_supply/battery/temp 2>/dev/null)
    pressure=$(awk '/^some / {for(i=1;i<=NF;i++) if($i ~ /^avg10=/) {split($i,v,"=");print v[2];exit}}' /proc/pressure/memory)
    cpu_pressure=$(awk '/^some / {for(i=1;i<=NF;i++) if($i ~ /^avg10=/) {split($i,v,"=");print v[2];exit}}' /proc/pressure/cpu)
    heartbeat=$(awk '/"sampleEpoch"/ {gsub(/,/,"",$2); print int($2);exit}' "$status" 2>/dev/null)
    now=$(date +%s)
    reason=''
    case "$available:$battery:$heartbeat" in
        *[!0-9:]*|::*|*::*) reason='missing-metrics' ;;
    esac
    if [ -z "$available" ] || [ -z "$battery" ] || [ -z "$heartbeat" ]; then
        reason='missing-metrics'
    elif [ "$available" -lt 1024 ] || [ "$battery" -ge 410 ]; then
        reason='memory-or-temperature'
    elif [ "$((now-heartbeat))" -gt 15 ] || [ "$((now-heartbeat))" -lt -5 ]; then
        reason='controller-heartbeat-lost'
    elif ! awk -v m="$pressure" -v c="$cpu_pressure" 'BEGIN {exit !(m!="" && c!="" && m<2 && c<80)}'; then
        reason='system-pressure'
    fi
    if [ -n "$reason" ]; then
        taskset -ap 1 "$pid" >/dev/null 2>&1
        if [ "$reason" != "$previous_reason" ]; then
            echo "$(date +%s) conservative-cpu0 reason=$reason availableMiB=$available"
        fi
    fi
    previous_reason="$reason"
    if [ -n "$available" ] && [ "$available" -lt 512 ]; then
        low_memory_samples=$((low_memory_samples+1))
    else
        low_memory_samples=0
    fi
    if [ "$low_memory_samples" -ge 3 ] && owned_build; then
        taskset -ap 1 "$pid" >/dev/null 2>&1
        kill -TERM "$pid"
        echo "$(date +%s) stopped-owned-build: sustained-memory-below-512MiB"
        exit 0
    fi
    sleep 5
done
echo "$(date +%s) build-ended-or-identity-changed"
