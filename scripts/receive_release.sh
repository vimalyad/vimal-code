#!/usr/bin/env bash
# Installed only in a dedicated deploy checkout; never resets the user's working tree.
set -euo pipefail
release_sha=${1:?Full SHA required}
release_image=${2:?Image digest required}
[[ "$release_sha" =~ ^[0-9a-f]{40}$ ]]
[[ "$release_image" =~ ^ghcr\.io/vimalyad/vimal-code@sha256:[0-9a-f]{64}$ ]]
cd /home/coder/vimal-code-deploy
[[ -f deploy/state/bootstrap.json ]] || { echo 'Bootstrap is not configured.' >&2; exit 1; }
exec 9>deploy/state/receive.lock
flock -n 9 || { echo "Another release or server cutover holds the receive lock." >&2; exit 1; }
[[ -z "$(git status --porcelain --untracked-files=no)" ]] || { echo 'Deployment checkout has local modifications; refusing overwrite.' >&2; exit 1; }
# The workspace points git at another account's login; this checkout has its own read-only key (core.sshCommand).
unset GIT_SSH_COMMAND GIT_ASKPASS
git fetch origin main
# Only commits already present on trusted main can execute migrations/deployment code.
git merge-base --is-ancestor "$release_sha" origin/main
git checkout --detach "$release_sha"
# The release job sends a short-lived registry token on standard input; the image is private. The login is kept in a
# temporary folder that is removed at once. Without a token the image must already be on this host.
pull_token=
[[ -t 0 ]] || IFS= read -r -t 15 pull_token || true
if [[ -n "$pull_token" ]]; then
  login=$(mktemp -d)
  trap 'sudo -n rm -rf "$login"' EXIT
  printf '%s' "$pull_token" | sudo -n docker --config "$login" login ghcr.io --username vimalyad --password-stdin >/dev/null 2>&1 || { echo 'Registry login failed.' >&2; exit 1; }
  unset pull_token
  sudo -n docker --config "$login" pull --quiet "$release_image"
  sudo -n rm -rf "$login"
fi
export VIMAL_CODE_RUNTIME_ROOT=/home/coder/vimal-code-runtime
export VIMAL_CODE_DOCKER_SUDO=1
python3 scripts/blue_green.py --sha "$release_sha" --image "$release_image"
# The shared browser relay follows the active release, restarting only when its code changed.
python3 scripts/deploy_browser_relay.py --sha "$release_sha" --image "$release_image"
