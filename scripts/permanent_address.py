#!/usr/bin/env python3
"""Keep the permanent workers.dev address pointed at the current Quick Tunnel.

Run once with --setup, which asks for a Cloudflare API token ("Workers Scripts: Edit" only). After that a timer
runs this every minute. It asks the local cloudflared for its address and contacts Cloudflare only when the address
or deploy/permanent-address.js changed. Without setup it does nothing. It never touches the tunnel or prints the token.
"""
import argparse
import getpass
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
import uuid

ROOT = Path(__file__).resolve().parents[1]
WORKER = ROOT / 'deploy/permanent-address.js'
FOLDER = Path(os.environ.get('CONTROL_USAGE_PERMANENT_ADDRESS_DIR', '/home/coder/recovery/permanent-address'))
API = 'https://api.cloudflare.com/client/v4'
QUICK_TUNNEL = 'http://127.0.0.1:20249/quicktunnel'  # The metrics address in subscription-meter-tunnel.service.
HOSTNAME = re.compile(r'(?!api\.)[a-z0-9-]+\.trycloudflare\.com')
TOKEN = re.compile(r'[A-Za-z0-9_-]{20,200}')
NAME = re.compile(r'[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?')
UNITS = ('control-usage-permanent-address.service', 'control-usage-permanent-address.timer')


class AddressError(Exception):
    """The message is safe to print."""
    def __init__(self, message, status=None, codes=()):
        super().__init__(message)
        self.status, self.codes = status, codes


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args): return None  # The token must never follow a redirect.


def api(token, method, path, body=None, content_type='application/json'):
    data = body if body is None or isinstance(body, bytes) else json.dumps(body).encode()
    request = urllib.request.Request(API + path, data=data, method=method, headers={'Authorization': 'Bearer ' + token})
    if data is not None: request.add_header('Content-Type', content_type)
    status = 200
    try:
        with urllib.request.build_opener(NoRedirect).open(request, timeout=30) as response: raw = response.read(1 << 20)
    except urllib.error.HTTPError as error: status, raw = error.code, error.read(1 << 16)
    except OSError as error: raise AddressError('Cloudflare did not answer (' + type(error).__name__ + ')') from None
    try: answer = json.loads(raw)
    except ValueError: answer = None
    if status == 200 and isinstance(answer, dict) and answer.get('success'): return answer.get('result')
    codes = [error['code'] for error in (answer or {}).get('errors') or [] if isinstance(error.get('code'), int)] if isinstance(answer, dict) else []
    hint = '. Check that the token is valid and has Workers Scripts: Edit' if status in (401, 403) else ''
    raise AddressError(f'Cloudflare refused {method} (HTTP {status}, codes {codes}){hint}', status, codes)


def current_tunnel():
    """The running tunnel's own answer: unlike its log, this cannot be an old address or one from an error message."""
    try:
        with urllib.request.urlopen(QUICK_TUNNEL, timeout=5) as response: name = json.loads(response.read(4096)).get('hostname')
    except (OSError, ValueError, AttributeError): return None
    return 'https://' + name if isinstance(name, str) and HOSTNAME.fullmatch(name) else None


def write_private(path, text):
    fd, temporary = tempfile.mkstemp(dir=path.parent, prefix='.' + path.name + '.')  # mkstemp creates it with mode 0600.
    try:
        with os.fdopen(fd, 'w') as handle:
            handle.write(text); handle.flush(); os.fsync(handle.fileno())
        os.replace(temporary, path)
    except BaseException:
        os.unlink(temporary); raise


def read_private(path):
    """None when the file is absent; refuses one that others can read."""
    try:
        with open(os.open(path, os.O_RDONLY | os.O_NOFOLLOW)) as handle:
            info = os.fstat(handle.fileno())
            if stat.S_IMODE(info.st_mode) & 0o077 or info.st_uid != os.geteuid():
                raise AddressError(path.name + ' must be owned by this user with mode 0600')
            return handle.read(65536)
    except FileNotFoundError: return None
    except OSError: raise AddressError('Cannot read ' + path.name) from None


def upload(token, account, name, address):
    boundary = uuid.uuid4().hex
    settings = {'main_module': 'worker.js', 'compatibility_date': '2026-12-01', 'observability': {'enabled': False},
                'bindings': [{'type': 'plain_text', 'name': 'TUNNEL', 'text': address}]}
    parts = [('name="metadata"', 'application/json', json.dumps(settings).encode()),
             ('name="worker.js"; filename="worker.js"', 'application/javascript+module', WORKER.read_bytes())]
    body = b''.join(f'--{boundary}\r\nContent-Disposition: form-data; {field}\r\nContent-Type: {kind}\r\n\r\n'.encode() + content + b'\r\n'
                    for field, kind, content in parts) + f'--{boundary}--\r\n'.encode()
    path = f'/accounts/{account}/workers/scripts/{name}'
    api(token, 'PUT', path, body, 'multipart/form-data; boundary=' + boundary)
    api(token, 'POST', path + '/subdomain', {'enabled': True, 'previews_enabled': False})


def update(show=False):
    token, saved = read_private(FOLDER / 'token'), read_private(FOLDER / 'settings.json')
    if not token or not saved: return
    settings, address = json.loads(saved), current_tunnel()
    if not address:
        print('The tunnel address is not known yet; the permanent address was left as it is.')
        return
    applied = {'tunnel': address, 'worker': hashlib.sha256(WORKER.read_bytes()).hexdigest()}
    if settings.get('applied') != applied:
        upload(token.strip(), settings['account'], settings['name'], address)
        write_private(FOLDER / 'settings.json', json.dumps({**settings, 'applied': applied}) + '\n')
        print(settings['url'] + ' now forwards to ' + address)
    elif show: print(settings['url'] + ' forwards to ' + address)


def install_timer():
    for command in (['install', '-m', '0644', *[str(ROOT / 'deploy' / unit) for unit in UNITS], '/etc/systemd/system/'],
                    ['systemctl', 'daemon-reload'], ['systemctl', 'enable', '--now', UNITS[1]]):
        subprocess.run(['sudo', '-n', *command], check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def reachable(url, attempts=30):
    """A new workers.dev name needs a minute or two before it answers."""
    for attempt in range(attempts):
        if attempt: time.sleep(5)
        try:
            with urllib.request.urlopen(url + '/', timeout=10) as response:
                if b'vimal-code' in response.read(65536): return True
        except (OSError, ValueError): pass
    return False


def setup(account=None, name='vimal-code'):
    if not NAME.fullmatch(name): raise AddressError('Use lowercase letters, digits and dashes for --name')
    if not current_tunnel(): raise AddressError('The tunnel address is not known. Check subscription-meter-tunnel, then run this again')
    token = getpass.getpass('Paste the Cloudflare API token (it is not shown): ').strip()
    if not TOKEN.fullmatch(token): raise AddressError('That does not look like a Cloudflare API token')
    accounts = [found['id'] for found in api(token, 'GET', '/accounts?per_page=50')]
    if account is None and len(accounts) != 1:
        raise AddressError(f'The token can use {len(accounts)} accounts. Run again with --account ACCOUNT_ID')
    account = account or accounts[0]
    if not re.fullmatch(r'[0-9a-f]{32}', account): raise AddressError('An account ID has 32 characters, 0-9 and a-f')
    path = f'/accounts/{account}/workers/subdomain'
    try: subdomain = (api(token, 'GET', path) or {}).get('subdomain')
    except AddressError as error:
        if error.status != 404 and 10007 not in error.codes: raise
        subdomain = None
    while not subdomain:
        wanted = input(f'Choose your address: https://{name}.____.workers.dev  Name: ').strip().lower()
        if not NAME.fullmatch(wanted): print('Use lowercase letters, digits and dashes.'); continue
        try: subdomain = api(token, 'PUT', path, {'subdomain': wanted})['subdomain']
        except AddressError as error:
            if error.status in (401, 403): raise
            print('That name was refused, probably because it is taken. Try another.')
    url = f'https://{name}.{subdomain}.workers.dev'
    FOLDER.mkdir(mode=0o700, parents=True, exist_ok=True)
    write_private(FOLDER / 'token', token + '\n')
    write_private(FOLDER / 'settings.json', json.dumps({'account': account, 'name': name, 'url': url}) + '\n')
    update()
    install_timer()
    print('Waiting for the new address to answer…')
    if reachable(url): print('Ready: ' + url)
    else: print('Uploaded, but ' + url + ' does not answer yet. Open it in a few minutes. The tunnel address still works.')


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--setup', action='store_true', help='ask for the token and create the address')
    parser.add_argument('--account', help='Cloudflare account ID, only when the token can use several')
    parser.add_argument('--name', default='vimal-code', help='first part of the address')
    parser.add_argument('--show', action='store_true', help='also print the address when nothing changed')
    args = parser.parse_args()
    try: setup(args.account, args.name) if args.setup else update(args.show)
    except AddressError as error: sys.exit('Permanent address: ' + str(error))
    except subprocess.CalledProcessError: sys.exit('Permanent address: it works, but its timer could not be installed. Run deploy/recover_workspace.sh')


if __name__ == '__main__': main()
