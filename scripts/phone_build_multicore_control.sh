#!/system/bin/sh
# User-authorized live boost for one existing build, independent of fastd.
# Never changes the governor, heap, thermal policy, or unrelated processes.
pid="$1"
marker="$2"
arm_file="$3"
status="$4"
low_memory_samples=0
previous_mode=''

owned_build() {
    [ -r "/proc/$pid/cmdline" ] &&
    tr '\000' '\n' <"/proc/$pid/cmdline" |
        grep -Fxq -- "-XX:ErrorFile=/tmp/aicode-phone-$marker-%p.log"
}

set_limits() {
    taskset -ap "$1" "$pid" >/dev/null 2>&1 || return 1
    if [ "$mode" != "$previous_mode" ]; then
        for thread in /proc/"$pid"/task/*; do
            tid=${thread##*/}
            current=$(awk -F') ' '{split($2,v," "); print v[17]}' "$thread/stat" 2>/dev/null)
            [ -n "$current" ] || continue
            delta=$(($2-current))
            [ "$delta" -eq 0 ] || renice -n "$delta" "$tid" >/dev/null 2>&1
        done
    fi
}

restore() {
    if owned_build; then
        mode='exiting-conservative'
        set_limits 1 19
    fi
}
trap restore EXIT
trap 'exit 0' HUP INT TERM

if [ "$5" = 'failsafe' ]; then
    while owned_build; do
        now=$(date +%s)
        heartbeat=$(sed -n 's/.*"sampleEpoch":\([0-9]*\).*/\1/p' "$status" 2>/dev/null)
        available=$(awk '/^MemAvailable:/ {print int($2/1024); exit}' /proc/meminfo)
        if [ -z "$heartbeat" ] || [ "$((now-heartbeat))" -gt 15 ] || [ "$((now-heartbeat))" -lt -5 ]; then
            rm -f "$arm_file"
            mode='controller-heartbeat-lost'
            set_limits 1 19
            if [ "$previous_mode" != "$mode" ]; then
                echo "$now fallback-to-cpu0: controller-heartbeat-lost"
            fi
            previous_mode="$mode"
        fi
        if [ -n "$available" ] && [ "$available" -lt 512 ]; then
            low_memory_samples=$((low_memory_samples+1))
        else
            low_memory_samples=0
        fi
        if [ "$low_memory_samples" -ge 3 ] && owned_build; then
            mode='sustained-low-memory'; set_limits 1 19
            kill -TERM "$pid"
            echo "$now stopped-only-owned-build: sustained-low-memory"
            exit 0
        fi
        sleep 5
    done
    exit 0
fi

while owned_build; do
    available=$(awk '/^MemAvailable:/ {print int($2/1024); exit}' /proc/meminfo)
    battery=$(cat /sys/class/power_supply/battery/temp 2>/dev/null)
    pressure=$(awk '/^some / {for(i=1;i<=NF;i++) if($i ~ /^avg10=/) {split($i,v,"=");print v[2];exit}}' /proc/pressure/memory)
    cpu_pressure=$(awk '/^some / {for(i=1;i<=NF;i++) if($i ~ /^avg10=/) {split($i,v,"=");print v[2];exit}}' /proc/pressure/cpu)
    mode='conservative-single-efficient'
    mask=1
    target_nice=19
    if [ -e "$arm_file" ] && [ -n "$available" ] && [ -n "$battery" ]; then
        if [ "$previous_mode" = 'faster-two-cores' ]; then
            min_free=768; max_temp=405; max_pressure=12; max_cpu=85
        else
            min_free=1024; max_temp=395; max_pressure=8; max_cpu=80
        fi
        if [ "$available" -ge "$min_free" ] && [ "$battery" -lt "$max_temp" ] &&
            awk -v m="$pressure" -v c="$cpu_pressure" -v mm="$max_pressure" -v mc="$max_cpu" \
                'BEGIN {exit !(m!="" && c!="" && m<mm && c<mc)}'; then
            mode='faster-two-cores'; mask=30; target_nice=15
        elif [ "$available" -ge 768 ] && [ "$battery" -lt 410 ] &&
            awk -v m="$pressure" -v c="$cpu_pressure" 'BEGIN {exit !(m!="" && c!="" && m<15 && c<90)}'; then
            mode='balanced-single-performance'; mask=10
        fi
    fi
    if ! set_limits "$mask" "$target_nice"; then
        echo "$(date +%s) affinity-update-failed; restoring conservative limits"
        exit 1
    fi
    now=$(date +%s)
    printf '{"pid":%s,"sampleEpoch":%s,"mode":"%s","cpuMask":"%s","nice":%s,"availableMiB":%s,"batteryDeciC":%s,"memoryPressure":"%s","cpuPressure":"%s"}\n' \
        "$pid" "$now" "$mode" "$mask" "$target_nice" "${available:-0}" "${battery:-0}" "$pressure" "$cpu_pressure" >"$status.tmp"
    mv "$status.tmp" "$status"
    if [ "$mode" != "$previous_mode" ]; then
        echo "$now mode=$mode mask=$mask nice=$target_nice availableMiB=$available batteryDeciC=$battery"
    fi
    previous_mode="$mode"
    if [ -n "$available" ] && [ "$available" -lt 512 ]; then
        low_memory_samples=$((low_memory_samples+1))
    else
        low_memory_samples=0
    fi
    if [ "$low_memory_samples" -ge 3 ] && owned_build; then
        echo "$now stopping-only-matched-build: sustained-low-memory"
        kill -TERM "$pid"
        exit 0
    fi
    sleep 5
done
echo "$(date +%s) build-ended-or-identity-changed"
