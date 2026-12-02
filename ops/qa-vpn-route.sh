#!/usr/bin/env bash
set -euo pipefail

# Private point-to-point route inside the existing authenticated WireGuard mesh.
case "$(hostname)" in
    personal-k8s-cp-1) role=gateway; local_ip=10.70.0.11; remote_ip=10.70.0.13; here=10.203.9.1; there=10.203.9.2 ;;
    personal-k8s-cp-3) role=edge; local_ip=10.70.0.13; remote_ip=10.70.0.11; here=10.203.9.2; there=10.203.9.1 ;;
    *) echo 'Unsupported QA routing node' >&2; exit 1 ;;
esac

stop_route() {
    ip link del qa-edge 2>/dev/null || true
    nft delete table ip qa_edge 2>/dev/null || true
}
case "${1:?expected start or stop}" in
    stop) stop_route; exit 0 ;;
    start) ;;
    *) exit 2 ;;
esac
test ! -e /sys/class/net/qa-edge
if nft list table ip qa_edge >/dev/null 2>&1; then exit 1; fi
ip route get "$remote_ip" | grep -q 'dev wg0'
test -z "$(ip addr show to "$here/32")"
if [[ $role == edge ]]; then
    for peer in 10.203.7.2 10.203.7.3; do test -z "$(ip route show exact "$peer/32")"; done
fi
trap stop_route ERR

if [[ $role == gateway ]]; then
    nft -f - <<'NFT'
table ip qa_edge {
    chain prerouting {
        type nat hook prerouting priority -110; policy accept;
        iifname "wg-qa" ip saddr { 10.203.7.2, 10.203.7.3 } ip daddr 10.203.8.10 tcp dport 443 dnat to 10.203.9.2:30443
    }
}
NFT
else
    nft -f - <<'NFT'
table ip qa_edge {
    chain prerouting {
        type filter hook prerouting priority -310; policy accept;
        iifname "qa-edge" ip saddr { 10.203.7.2, 10.203.7.3 } ip daddr 10.203.9.2 tcp dport 30443 accept
        iifname "qa-edge" drop
        ip daddr 10.203.9.2 drop
    }
}
NFT
fi
ip tunnel add qa-edge mode ipip local "$local_ip" remote "$remote_ip" dev wg0 ttl 64
ip addr add "$here" peer "$there/32" dev qa-edge
ip link set dev qa-edge mtu 1400 up
if [[ $role == edge ]]; then
    for peer in 10.203.7.2 10.203.7.3; do ip route add "$peer/32" dev qa-edge; done
fi
