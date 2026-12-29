# Permanent address

The public address belongs to a Cloudflare Quick Tunnel and changes if the tunnel process ends. This optional setup adds an address that never changes, such as `https://vimal-code.YOUR_NAME.workers.dev`. A small Cloudflare Worker behind it forwards every request to the current tunnel. The tunnel address keeps working too.

## Set it up

You need about five minutes. It is free and needs no card or domain.

1. [Create a Cloudflare account](https://dash.cloudflare.com/sign-up) and confirm the email.
2. [Open this prepared token form](https://dash.cloudflare.com/profile/api-tokens?permissionGroupKeys=%5B%7B%22key%22%3A%22workers_scripts%22%2C%22type%22%3A%22edit%22%7D%5D&accountId=%2A&zoneId=all&name=vimal-code%20permanent%20address). It should list one permission, **Workers Scripts: Edit**. Leave the expiry empty, select **Continue to summary**, then **Create Token**, and copy it.
3. In the workspace terminal, run this and paste the token when asked:

```sh
python3 /home/coder/control-usage-deploy/scripts/permanent_address.py --setup
```

If the account has no `workers.dev` name yet, the command asks you to choose one. It ends by printing the address. It never restarts the tunnel.

Then open the new address, sign in and use **Setup** there to get the new commands. Members can switch when it suits them; each switches once. For MCP, change `CONTROL_USAGE_URL` and sign in again. For the browser extension, set **Relay address** in its settings to `https://YOUR_ADDRESS/browser`: the download always names the tunnel address.

## How it stays current

`control-usage-permanent-address.timer` runs every minute. It asks the local tunnel for its address and contacts Cloudflare only when the address or `deploy/permanent-address.js` changed. `recover_workspace.sh` does the same and prints the address. After a change, allow about a minute. If an update fails, the service shows as failed and the next run tries again:

```sh
journalctl -u control-usage-permanent-address -n 20 --no-pager
```

The token is in `/home/coder/recovery/permanent-address/token`, readable only by `coder`. To replace it, run `--setup` again. To stop, disable the timer, delete that folder, delete the Worker in the Cloudflare dashboard and revoke the token.

## What to expect

Figures are from [Cloudflare's documentation](https://developers.cloudflare.com/workers/platform/limits/) on 29 December 2026.

| Free plan limit | Our use |
| --- | --- |
| 100,000 requests a day, reset at midnight UTC | About 2,000 to 6,000 |
| No general limit per second | Peak 34 |
| 100 MB request body | Some requests are over 30 MB |
| 10 ms of CPU per request; waiting and streaming do not count | One forwarding step |
| No time limit while the client stays connected | Replies stream for minutes |

- At the daily limit the permanent address answers with Cloudflare error 1027 until midnight UTC. The tunnel address still works.
- Cloudflare updates its runtime regularly and gives open connections up to 20 minutes to finish. Very long replies and browser connections can occasionally be cut.
- The [Quick Tunnel's own limits](https://developers.cloudflare.com/cloudflare-one/networks/connectors/cloudflare-tunnel/do-more-with-tunnels/trycloudflare/) still apply: 200 requests at once, no uptime guarantee and no official support for event streams. The Worker cannot help while the gateway itself is down; it answers 503 with `Retry-After`.
- The Worker does not repeat requests, log or store anything. Traffic passes through your Cloudflare account, so protect that login with two-factor authentication: whoever controls it can read or redirect traffic.
- Access records show a Cloudflare address instead of the visitor's for requests that came through the Worker. Sign-in and request limits count accounts and keys, not addresses, so they do not change.
