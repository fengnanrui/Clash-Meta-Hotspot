#!/system/bin/sh
# Private to CMFA Hotspot. Do not flush system chains or system routing tables.
set -eu
OWNER_PID=$1
LEASE=$2
OVERRIDE=${3:-}
TABLE=17963
PRIORITY=17663
[ "$(getprop ro.build.version.sdk)" -lt 31 ] || PRIORITY=20663
F=CMFA_HS_F
N=CMFA_HS_N
D=CMFA_HS_D
V6=CMFA_HS_6
LOCK="${LEASE%/*}/hotspot-root.lock"
NETWORKS=""
TUN=""
OLD_OFFLOAD=""
OWNED=0
say() { echo "CMFA_STATUS: $*"; }
fail() { say "ERROR Failed / 失败: $*"; exit 1; }
valid_iface() {
    case "$1" in ''|*[!a-zA-Z0-9_.-]*) return 1;; esac
    [ "${#1}" -le 15 ] && [ -d "/sys/class/net/$1" ]
}
# Print the connected network for the primary address, including non-octet prefixes.
hotspot_network() {
    addresses=$(ip -o -4 addr show dev "$1" scope global) || return 1
    address=$(echo "$addresses" |
        sed -n 's/.* inet \([0-9.]*\/[0-9]*\) .*/\1/p' | head -n 1)
    [ -n "$address" ] || return 1
    prefix=${address#*/}
    [ "$prefix" -gt 0 ] && [ "$prefix" -le 32 ] || return 1
    remaining=$prefix
    network=""
    for octet in $(echo "${address%/*}" | tr '.' ' '); do
        if [ "$remaining" -ge 8 ]; then
            remaining=$((remaining - 8))
        else
            octet=$((octet & (255 << (8 - remaining))))
            remaining=0
        fi
        network="${network:+$network.}$octet"
    done
    echo "$network/$prefix"
}
ipt() { iptables -w 3 "$@"; }
ip6t() { ip6tables -w 3 "$@"; }
G=CMFA_HS_G
GUARDED=""
routes() {
    if result=$(ip -4 route show table "$TABLE" 2>&1); then
        echo "$result"
    else
        case "$result" in *"FIB table does not exist"*) return 0;; *) return 1;; esac
    fi
}
# During replacement, block forwarding on both previous and incoming interfaces.
guard() {
    for tool in ipt ip6t; do
        "$tool" -S "$G" >/dev/null 2>&1 || "$tool" -N "$G"
        for item in $NETWORKS $READY; do
            dev=${item%%:*}
            "$tool" -C "$G" -i "$dev" -j DROP 2>/dev/null || "$tool" -A "$G" -i "$dev" -j DROP
        done
        "$tool" -C FORWARD -j "$G" 2>/dev/null || "$tool" -I FORWARD 1 -j "$G"
    done
    GUARDED=1
}
unguard() {
    for tool in ipt ip6t; do
        if "$tool" -S "$G" >/dev/null 2>&1; then
            "$tool" -D FORWARD -j "$G" 2>/dev/null || true
            "$tool" -F "$G"
            "$tool" -X "$G"
        fi
    done
    GUARDED=""
}
first() {
    parent=$1; child=$2; shift 2
    list=$("$@" -S "$parent") || return 1
    top=$(echo "$list" | grep "^-A $parent " | head -n 1)
    if [ "$parent" = FORWARD ] && [ -n "$GUARDED" ]; then
        [ "$top" = "-A FORWARD -j $G" ] || return 1
        top=$(echo "$list" | grep "^-A $parent " | sed -n '2p')
    fi
    [ "$top" = "-A $parent -j $child" ]
}
policy() {
    echo "$rules" | awk -v p="$PRIORITY:" -v dev="$1" -v dst="$2" -v tbl="$TABLE" '
      $1 == p {
          iif=""; to=""; table=""
          for (j=2; j<NF; j++) {
              if ($j=="iif") iif=$(j+1)
              if ($j=="to") to=$(j+1)
              if ($j=="lookup" || $j=="table") table=$(j+1)
          }
          if (iif==dev && to==dst && table==tbl) ok=1
      } END {exit !ok}'
}
verify() {
    first FORWARD "$F" ipt && first FORWARD "$V6" ip6t &&
        first POSTROUTING "$N" ipt -t nat && first PREROUTING "$D" ipt -t nat || return 1
    [ "$(settings get global tether_offload_disabled)" = 1 ] || return 1
    rules=$(ip -4 rule show) || return 1
    rt=$(routes) || return 1
    for row in $NETWORKS; do
        dev=${row%%:*}; net=${row#*:}
        ip6t -C "$V6" -i "$dev" -j DROP && ipt -C "$F" -i "$dev" -j DROP || return 1
        [ -n "$TUN" ] || continue
        echo "$rt" | awk -v t="$TUN" -v d="$dev" -v n="$net" '
          $1=="default" && $2=="dev" && $3==t {a=1}
          $1==n && $2=="dev" && $3==d {b=1}
          END {exit !(a && b)}' || return 1
        policy "$dev" "" && policy "$TUN" "$net" || return 1
        ipt -C "$F" -i "$dev" -o "$TUN" -j ACCEPT &&
            ipt -C "$F" -i "$TUN" -o "$dev" -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT &&
            ipt -t nat -C "$N" -s "$net" -o "$TUN" -j MASQUERADE || return 1
        for proto in udp tcp; do
            ipt -t nat -C "$D" -i "$dev" -p "$proto" --dport 53 -j DNAT --to-destination 172.19.0.2:53 || return 1
        done
    done
}
hook() {
    parent=$1; child=$2; position=$3; shift 3
    if ! first "$parent" "$child" "$@"; then
        "$@" -D "$parent" -j "$child" 2>/dev/null || true
        "$@" -I "$parent" "$position" -j "$child"
    fi
}
ensure_chains() {
    ipt -S "$F" >/dev/null 2>&1 || ipt -N "$F"
    ipt -t nat -S "$N" >/dev/null 2>&1 || ipt -t nat -N "$N"
    ipt -t nat -S "$D" >/dev/null 2>&1 || ipt -t nat -N "$D"
    ip6t -S "$V6" >/dev/null 2>&1 || ip6t -N "$V6"
    hook FORWARD "$F" 2 ipt
    hook POSTROUTING "$N" 1 ipt -t nat
    hook PREROUTING "$D" 1 ipt -t nat
    hook FORWARD "$V6" 2 ip6t
}
clear_routes() {
    for entry in $NETWORKS; do
        ip -4 rule del priority "$PRIORITY" iif "${entry%%:*}" lookup "$TABLE" 2>/dev/null || true
        if [ -n "$TUN" ]; then
            ip -4 rule del priority "$PRIORITY" iif "$TUN" to "${entry#*:}" lookup "$TABLE" 2>/dev/null || true
        fi
    done
    ip -4 route flush table "$TABLE" 2>/dev/null || true
}
cleanup() {
    rc=$?
    trap - EXIT
    set +e
    if [ "$OWNED" = 0 ]; then
        rm -f "$LOCK/boot"
        rmdir "$LOCK"
        exit "$rc"
    fi
    unguard
    clear_routes
    ipt -D FORWARD -j "$F" 2>/dev/null
    ipt -t nat -D POSTROUTING -j "$N" 2>/dev/null
    ipt -t nat -D PREROUTING -j "$D" 2>/dev/null
    ip6t -D FORWARD -j "$V6" 2>/dev/null
    ipt -F "$F"; ipt -X "$F"
    ipt -t nat -F "$N"; ipt -t nat -X "$N"
    ipt -t nat -F "$D"; ipt -t nat -X "$D"
    ip6t -F "$V6"; ip6t -X "$V6"
    if [ "$(settings get global tether_offload_disabled)" = 1 ]; then
        if [ "$OLD_OFFLOAD" = null ]; then settings delete global tether_offload_disabled >/dev/null
        else settings put global tether_offload_disabled "$OLD_OFFLOAD"; fi
    fi
    left=""
    rt=$(routes) && [ -z "$rt" ] || left="$left routes"
    rules=$(ip -4 rule show) || left="$left policy-read"
    if echo "$rules" | grep -Eq "(lookup|table)[[:space:]]+$TABLE([[:space:]]|$)"; then left="$left policies"; fi
    check_table() {
        listing=$("$@" -S) || left="$left firewall-read"
        if echo "$listing" | grep -Eq '(-N|-j) CMFA_HS_[FND6G]( |$)'; then left="$left firewall"; fi
    }
    check_table ipt
    check_table ip6t
    check_table ipt -t nat
    [ "$(settings get global tether_offload_disabled)" = "$OLD_OFFLOAD" ] || left="$left offload"
    rm -f "$LOCK/boot"
    rmdir "$LOCK" || left="$left lock"
    if [ -n "$left" ]; then
        say "CLEANUP_FAILED$left"
        exit 2
    fi
    say "CLEAN Stopped; rules cleaned"
    exit "$rc"
}
[ "$(id -u)" = 0 ] || fail "root required"
[ -f "$LEASE" ] && kill -0 "$OWNER_PID" 2>/dev/null || exit 0
case "$OVERRIDE" in *[!a-zA-Z0-9_.-]*) fail "invalid interface name";; esac
[ "${#OVERRIDE}" -le 15 ] || fail "invalid interface name"
# Wait briefly for an earlier service session's lease watchdog to finish cleanup.
attempt=0
BOOT=$(cat /proc/sys/kernel/random/boot_id)
until mkdir "$LOCK" 2>/dev/null; do
    if [ -f "$LOCK/boot" ] && [ "$(cat "$LOCK/boot")" != "$BOOT" ]; then
        rm -f "$LOCK/boot"
        rmdir "$LOCK" || fail "stale session lock cannot be removed"
        continue
    fi
    attempt=$((attempt + 1))
    [ "$attempt" -lt 10 ] || fail "previous session still running; restart phone if force-killed"
    sleep 1
done
trap cleanup EXIT
trap 'exit 0' HUP INT TERM
echo "$BOOT" > "$LOCK/boot"
# Refuse to overwrite unknown state; all changes below are owned by this session.
existing_rules=$(ip -4 rule show)
existing_routes=$(routes) || fail "cannot read reserved routes"
if echo "$existing_rules" | grep -Eq "(lookup|table)[[:space:]]+$TABLE([[:space:]]|$)" ||
   [ -n "$existing_routes" ] ||
   ipt -S "$G" >/dev/null 2>&1 || ip6t -S "$G" >/dev/null 2>&1 ||
   ipt -S "$F" >/dev/null 2>&1 || ipt -t nat -S "$N" >/dev/null 2>&1 ||
   ipt -t nat -S "$D" >/dev/null 2>&1 || ip6t -S "$V6" >/dev/null 2>&1; then
    fail "reserved routing state is occupied; reboot to clear stale rules"
fi
OLD_OFFLOAD=$(settings get global tether_offload_disabled)
OWNED=1
TICKS=0
settings put global tether_offload_disabled 1
say "WAIT Waiting for hotspot / 等待热点；若热点已经开启，请关闭后重新开启热点"
report() {
    if [ -n "$TUN" ] && [ -n "$NETWORKS" ]; then
        say "READY Rules installed $NETWORKS -> $TUN (IPv4)"
    else
        say "WAIT VPN/hotspot"
    fi
}
LAST=""
while [ -f "$LEASE" ] && kill -0 "$OWNER_PID" 2>/dev/null; do
    # Match our established VpnService address instead of guessing tun0 or selecting another VPN.
    if ! addresses=$(ip -o -4 addr show); then say "UNKNOWN ip"; sleep 3; continue; fi
    NEXT_TUN=$(echo "$addresses" | sed -n 's/^[0-9]*: \([^ ]*\)[[:space:]]*inet 172\.19\.0\.1\/30 .*/\1/p' | head -n 1)
    if [ -n "$OVERRIDE" ]; then
        NEXT_IFACES=$OVERRIDE
    else
        # AOSP IpServer.dump prints "<iface> - TetheredState - ...".
        dump=$(dumpsys tethering 2>/dev/null) || dump=""
        case "$dump" in *" - TetheredState"*) ;; *)
            extra=$(dumpsys connectivity 2>/dev/null) || extra=""
            dump="$dump
$extra"
        esac
        NEXT_IFACES=$(echo "$dump" | sed -n 's/^[[:space:]]*\([^[:space:]]*\) - TetheredState.*/\1/p' | sort -u | tr '\n' ' ')
    fi
    uncertain=""
    for item in $NETWORKS; do
        prev=${item%%:*}
        valid_iface "$prev" || continue
        case " $NEXT_IFACES " in *" $prev "*) continue;; esac
        if [ -z "$OVERRIDE" ] && ! echo "$dump" | awk -v i="$prev" '
           $1==i && $2=="-" && ($3=="AvailableState" || $3=="UnavailableState") {ok=1}
           END {exit !ok}'; then uncertain=1; fi
    done
    READY=""
    for i in $NEXT_IFACES; do
        valid_iface "$i" || { uncertain=1; continue; }
        [ "$i" != "$NEXT_TUN" ] && [ "$i" != lo ] || continue
        # Android can keep the connected route in a per-network routing table.
        # Derive the prefix from the primary IPv4 address assigned to the hotspot.
        cidr=$(hotspot_network "$i") || { uncertain=1; continue; }
        READY="$READY $i:$cidr"
    done
    if [ -n "$uncertain" ]; then
        say "UNKNOWN interface probe"
        READY=$NETWORKS
    fi
    KEY="$NEXT_TUN:$READY"
    TICKS=$((TICKS + 1))
    if [ "$TICKS" -ge 5 ] && [ "$KEY" = "$LAST" ]; then
        TICKS=0
        if ! verify; then
            LAST=""
        elif [ -z "$uncertain" ]; then
            report
        fi
    fi
    if [ "$KEY" != "$LAST" ]; then
        say "REPAIR checking rules"
        TICKS=0
        guard
        settings put global tether_offload_disabled 1
        ensure_chains
        clear_routes
        ipt -F "$F"; ipt -t nat -F "$N"; ipt -t nat -F "$D"; ip6t -F "$V6"
        NETWORKS=$READY
        TUN=$NEXT_TUN
        # IPv6 is intentionally blocked on shared interfaces while this IPv4 feature is active.
        for entry in $NETWORKS; do
            i=${entry%%:*}
            ip6t -A "$V6" -i "$i" -j DROP
            if [ -n "$TUN" ]; then ipt -A "$F" -i "$i" -o "$TUN" -j ACCEPT; fi
            ipt -A "$F" -i "$i" -j DROP
        done
        if [ -n "$TUN" ] && [ -n "$NETWORKS" ]; then
            ip -4 route replace default dev "$TUN" table "$TABLE"
            for entry in $NETWORKS; do
                i=${entry%%:*}
                CIDR=${entry#*:}
                ip -4 route replace "$CIDR" dev "$i" table "$TABLE"
                # Only NAT hotspot clients; phone-originated traffic retains normal VPN behavior.
                ipt -t nat -A "$N" -s "$CIDR" -o "$TUN" -j MASQUERADE
                for proto in udp tcp; do
                    ipt -t nat -A "$D" -i "$i" -p "$proto" --dport 53 -j DNAT --to-destination 172.19.0.2:53
                done
                ipt -I "$F" 1 -i "$TUN" -o "$i" -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT
                ip -4 rule add priority "$PRIORITY" iif "$i" lookup "$TABLE"
                ip -4 rule add priority "$PRIORITY" iif "$TUN" to "$CIDR" lookup "$TABLE"
            done
        fi
        if verify; then
            unguard
            if first FORWARD "$F" ipt && first FORWARD "$V6" ip6t; then
                LAST=$KEY
                if [ -z "$uncertain" ]; then report; fi
            else
                LAST=""
            fi
        else
            say "REPAIR incomplete rules"
            LAST=""
        fi
    fi
    sleep 3
done
