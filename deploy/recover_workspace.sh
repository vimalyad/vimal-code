#!/usr/bin/env bash
# Puts the gateway back after a workspace stop wiped the system disk. Safe to run again at any time.
#   bash /home/coder/vimal-code-deploy/deploy/recover_workspace.sh
# /home/coder survives a stop and holds Docker's data; packages, services and timers do not survive.
# Never deletes data, never restarts a healthy tunnel or container.
set -euo pipefail
H=/home/coder; D=$H/vimal-code-deploy; U=/etc/systemd/system; B=$H/recovery/bin
say() { printf '\n== %s\n' "$*"; }
. "$D/deploy/install_units.sh"
say "1. Docker, with its data on the disk that survives"
[ -d $H/docker-data ] || { echo "docker-data is missing: restore from backup instead (docs/operations.md)"; exit 1; }
missing=(); for p in rclone jq; do dpkg -s "$p" >/dev/null 2>&1 || missing+=("$p"); done
# Some workspace images already ship Docker; installing a second build over it would break both.
command -v docker >/dev/null || missing+=(docker.io docker-compose-v2 docker-buildx)
if [ ${#missing[@]} -gt 0 ]; then
  sudo -n apt-get update -qq </dev/null
  sudo -n DEBIAN_FRONTEND=noninteractive apt-get install -y -qq "${missing[@]}" </dev/null >/dev/null
fi
# A fresh system disk comes back with the image's own settings, which point at storage that a stop wipes.
if [ "$(sudo -n jq -r '."data-root" // empty' /etc/docker/daemon.json 2>/dev/null)" != $H/docker-data ] || ! sudo -n grep -qs "^root = \"$H/containerd-data\"" /etc/containerd/config.toml; then
  sudo -n systemctl stop docker.socket docker containerd 2>/dev/null || true
  { sudo -n cat /etc/docker/daemon.json 2>/dev/null || echo '{}'; } | jq --arg d $H/docker-data '. + {"data-root":$d}' | put 0644 /etc/docker/daemon.json
  printf 'root = "%s/containerd-data"\ndisabled_plugins = ["cri"]\n' "$H" | put 0644 /etc/containerd/config.toml
  sudo -n systemctl start containerd
fi
sudo -n systemctl enable --now docker >/dev/null 2>&1
[ "$(sudo -n docker info --format '{{.DockerRootDir}}')" = $H/docker-data ] || { echo "Docker is not using $H/docker-data; stopping"; exit 1; }

say "2. Services and scheduled jobs"
mkdir -p "$B"
if command -v cloudflared >/dev/null; then cmp -s "$(command -v cloudflared)" "$B/cloudflared" || install -m 0755 "$(command -v cloudflared)" "$B/cloudflared"
else sudo -n install -m 0755 "$B/cloudflared" /usr/local/bin/cloudflared; fi
install_units
for t in "$U"/vimal-code-*.timer; do sudo -n systemctl enable --now "$(basename "$t")" 2>/dev/null; done

say "3. Database, gateway and public address"
C=vimal-code-timescaledb-1
for i in $(seq 60); do [ "$(sudo -n docker inspect --format '{{.State.Health.Status}}' $C 2>/dev/null)" = healthy ] && break
  [ "$i" = 1 ] && sudo -n docker start $C >/dev/null; sleep 2; done
q() { sudo -n docker exec $C psql -X -U meter -d meter -Atc "$1"; }
mkdir -p -m 700 $H/vimal-code-wal/incoming
q "ALTER SYSTEM SET max_slot_wal_keep_size='20GB'" >/dev/null; q "ALTER SYSTEM SET archive_timeout='120s'" >/dev/null; q "SELECT pg_reload_conf()" >/dev/null
[ "$(q "SELECT count(*) FROM pg_replication_slots WHERE slot_name='control_usage_wal'")" = 1 ] || { echo "Backup slot missing; verify WAL continuity before recreating it" >&2; exit 1; }
sudo -n systemctl enable --now vimal-code-wal-receive.service "$(tunnel_unit).service" 2>/dev/null
active=$(jq -r .active "$D/deploy/state/release.json")
for c in audit-kafka-1 openai-broker-1 browser-relay-1 audit-worker-1 "app-$active-1" prometheus-1 public-edge-1; do
  n=vimal-code-$c; [ "$(sudo -n docker inspect --format '{{.State.Running}}' "$n" 2>/dev/null)" = true ] || sudo -n docker start "$n"; done

say "4. Result"
for i in $(seq 45); do code=$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:8182/ || true); [ "$code" = 200 ] && break; sleep 2; done
echo "gateway: HTTP $code"
url=$(sudo -n journalctl -u "$(tunnel_unit)" --no-pager -o cat | grep -oE 'https://[a-z0-9-]+\.trycloudflare\.com' | grep -v '//api\.' | tail -1 || true)
echo "address: ${url:-not known yet}"
# Prints nothing unless a permanent address was set up (docs/permanent-address.md). A failure here must not hide the results.
python3 "$D/scripts/permanent_address.py" --show || true
systemctl --failed --no-legend --plain | grep -E 'vimal-code|subscription-meter-tunnel' || echo "no failed services"
[ "$code" = 200 ]
