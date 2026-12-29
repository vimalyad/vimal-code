# Sourced by recover_workspace.sh and scripts/rename_server.py. Installs this checkout's services and timers; starts nothing.
H=${H:-/home/coder}; D=${D:-$H/vimal-code-deploy}; U=${U:-/etc/systemd/system}
put() { # put <mode> <destination>: install stdin only when it differs
  local t; t=$(mktemp); cat > "$t"
  sudo -n cmp -s "$t" "$2" || { sudo -n install -D -m "$1" "$t" "$2"; echo "installed $2"; }; rm -f "$t"; }
# The public address belongs to the running tunnel process, so a tunnel started under its earlier unit name keeps that
# name until the workspace stops and the address changes anyway. Two tunnels must never run together.
# "activating" counts: it is a tunnel between two automatic restarts.
tunnel_unit() { case $(systemctl show subscription-meter-tunnel.service -p ActiveState --value) in active|activating|reloading) echo subscription-meter-tunnel;; *) echo vimal-code-tunnel;; esac; }
install_units() {
  local f home p r=$D/deploy/vimal-code-openai-refresh skip=
  [ "$(tunnel_unit)" = vimal-code-tunnel ] || skip=vimal-code-tunnel.service
  for f in "$D"/deploy/*.service "$D"/deploy/*.timer; do
    [ "$(basename "$f")" = "$skip" ] || put 0644 "$U/$(basename "$f")" < "$f"; done
  for home in "$H"/vimal-code-openai/codex-home-*; do
    [ -d "$home" ] || continue
    p=${home##*/codex-home-}; [[ $p =~ ^[a-z0-9]+$ ]] || continue
    # Each login has its own job and token folder; two jobs must never share one login.
    sed -e "s#codex-home\$#codex-home-$p#" -e "s#^Environment=VIMAL_CODE_OPENAI_TOKEN_DIR=.*#Environment=VIMAL_CODE_OPENAI_TOKEN_DIR=$D/secrets/extra-credentials/codex-$p#" "$r.service" | put 0644 "$U/vimal-code-openai-refresh-$p.service"
    sed -e "s#^Unit=.*#Unit=vimal-code-openai-refresh-$p.service#" "$r.timer" | put 0644 "$U/vimal-code-openai-refresh-$p.timer"
    grep -q "/codex-home-$p\$" "$U/vimal-code-openai-refresh-$p.service" && grep -q "/codex-$p\$" "$U/vimal-code-openai-refresh-$p.service" || { echo "renewal job for $p is wrong; stopping"; return 1; }
  done
  sudo -n systemctl daemon-reload
}
