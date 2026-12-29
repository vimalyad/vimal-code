import contextlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib.util
import io
import json
from pathlib import Path
import re
import subprocess
import tempfile
import threading
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location('permanent_address', ROOT / 'scripts/permanent_address.py')
tool = importlib.util.module_from_spec(spec)
spec.loader.exec_module(tool)
TOKEN, ACCOUNT = 'secret-token_' + 'x' * 27, 'a' * 32


class Services(BaseHTTPRequestHandler):
    """The local cloudflared and the Cloudflare API."""
    def log_message(self, *args): pass

    def answer(self, status, value):
        data = json.dumps(value).encode()
        self.send_response(status); self.send_header('Content-Length', str(len(data))); self.end_headers(); self.wfile.write(data)

    def handle_request(self):
        state = self.server.state
        if self.path == '/quicktunnel': return self.answer(200, {'hostname': state['tunnel']})
        body = self.rfile.read(int(self.headers.get('Content-Length', 0)))
        state['calls'].append((self.command, self.path.split('?')[0], self.headers.get('Content-Type'), body))
        if self.headers.get('Authorization') != 'Bearer ' + TOKEN or state['refuse']:
            return self.answer(state['refuse'] or 403, {'success': False, 'errors': [{'code': 10000, 'message': 'echo ' + TOKEN}]})
        if self.path.startswith('/accounts?'): return self.answer(200, {'success': True, 'result': [{'id': a} for a in state['accounts']]})
        if self.path.endswith('/workers/subdomain'):
            if self.command == 'PUT':
                wanted = json.loads(body)['subdomain']
                if wanted == 'taken': return self.answer(409, {'success': False, 'errors': [{'code': 10032, 'message': 'taken'}]})
                state['subdomain'] = wanted
            if not state['subdomain']: return self.answer(404, {'success': False, 'errors': [{'code': 10007, 'message': 'none'}]})
            return self.answer(200, {'success': True, 'result': {'subdomain': state['subdomain']}})
        self.answer(200, {'success': True, 'result': {}})
    do_GET = do_PUT = do_POST = handle_request


class PermanentAddressTests(unittest.TestCase):
    def setUp(self):
        self.server = ThreadingHTTPServer(('127.0.0.1', 0), Services)
        self.state = self.server.state = {'tunnel': 'first-name.trycloudflare.com', 'calls': [], 'refuse': 0, 'accounts': [ACCOUNT], 'subdomain': None}
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.addCleanup(self.server.server_close); self.addCleanup(self.server.shutdown)
        temporary = tempfile.TemporaryDirectory(); self.addCleanup(temporary.cleanup)
        self.folder = Path(temporary.name) / 'recovery/permanent-address'
        base = f'http://127.0.0.1:{self.server.server_port}'
        for name, value in (('API', base), ('QUICK_TUNNEL', base + '/quicktunnel'), ('FOLDER', self.folder)):
            patcher = patch.object(tool, name, value); patcher.start(); self.addCleanup(patcher.stop)

    def configure(self):
        self.folder.mkdir(parents=True, mode=0o700)
        tool.write_private(self.folder / 'token', TOKEN + '\n')
        tool.write_private(self.folder / 'settings.json', json.dumps({'account': ACCOUNT, 'name': 'vimal-code', 'url': 'https://vimal-code.team.workers.dev'}))

    def run_tool(self, *args):
        output = io.StringIO()
        with contextlib.redirect_stdout(output), patch('sys.argv', ['permanent_address.py', *args]):
            try: tool.main()
            except SystemExit as stop: output.write(str(stop.code))
        self.assertNotIn(TOKEN, output.getvalue())
        return output.getvalue()

    def test_without_setup_it_does_nothing(self):
        self.assertEqual(self.run_tool('--show'), ''); self.assertEqual(self.state['calls'], [])

    def test_contacts_cloudflare_only_when_the_address_or_the_worker_changed(self):
        self.configure()
        self.assertIn('now forwards to https://first-name.trycloudflare.com', self.run_tool())
        script = f'/accounts/{ACCOUNT}/workers/scripts/vimal-code'
        self.assertEqual([call[:2] for call in self.state['calls']], [('PUT', script), ('POST', script + '/subdomain')])
        _, _, kind, body = self.state['calls'][0]
        parts = body.split(b'--' + kind.split('boundary=')[1].encode())
        settings = json.loads(parts[1].split(b'\r\n\r\n', 1)[1])
        self.assertEqual(settings['bindings'], [{'type': 'plain_text', 'name': 'TUNNEL', 'text': 'https://first-name.trycloudflare.com'}])
        self.assertEqual(settings['observability'], {'enabled': False})
        self.assertEqual(parts[2].split(b'\r\n\r\n', 1)[1].removesuffix(b'\r\n'), tool.WORKER.read_bytes())
        self.assertEqual(parts[3], b'--\r\n')
        self.assertEqual(json.loads(self.state['calls'][1][3]), {'enabled': True, 'previews_enabled': False})
        self.state['calls'].clear()
        self.assertEqual(self.run_tool(), ''); self.assertIn('forwards to https://first-name', self.run_tool('--show')); self.assertEqual(self.state['calls'], [])
        self.state['tunnel'] = 'second-name.trycloudflare.com'
        self.assertIn('second-name', self.run_tool()); self.assertEqual(len(self.state['calls']), 2)
        with tempfile.NamedTemporaryFile() as changed, patch.object(tool, 'WORKER', Path(changed.name)): self.run_tool()
        self.assertEqual(len(self.state['calls']), 4)

    def test_never_points_anywhere_but_a_quick_tunnel(self):
        self.configure()
        for name in ('', None, 'api.trycloudflare.com', 'evil.example', 'a.trycloudflare.com.evil.example', 'a.b.trycloudflare.com', 'a.trycloudflare.com/x', 'a.trycloudflare.com\n'):
            self.state['tunnel'] = name
            self.assertIn('not known', self.run_tool(), name)
        with patch.object(tool, 'QUICK_TUNNEL', 'http://127.0.0.1:9/quicktunnel'): self.assertIn('not known', self.run_tool())
        self.assertEqual(self.state['calls'], [])

    def test_a_refused_update_is_reported_and_tried_again(self):
        self.configure(); self.state['refuse'] = 403
        self.assertIn('HTTP 403', self.run_tool())
        self.state['refuse'] = 0
        self.assertIn('now forwards', self.run_tool())

    def test_refuses_files_others_can_read_and_redirects(self):
        self.configure(); (self.folder / 'token').chmod(0o644)
        self.assertIn('0600', self.run_tool()); self.assertEqual(self.state['calls'], [])
        self.assertIsNone(tool.NoRedirect().redirect_request(None, None, 302, '', {}, 'https://elsewhere.example'))

    def test_setup_asks_for_the_token_and_a_free_name_then_starts_the_timer(self):
        with patch.object(tool.getpass, 'getpass', return_value=TOKEN), patch('builtins.input', side_effect=['Not OK!', 'taken', 'team']), \
                patch.object(tool.subprocess, 'run') as run, patch.object(tool, 'reachable', return_value=True) as reachable:
            output = self.run_tool('--setup')
        self.assertIn('Ready: https://vimal-code.team.workers.dev', output); reachable.assert_called_once_with('https://vimal-code.team.workers.dev')
        self.assertEqual({p.name: p.stat().st_mode & 0o777 for p in self.folder.iterdir()}, {'token': 0o600, 'settings.json': 0o600})
        self.assertEqual(self.folder.stat().st_mode & 0o777, 0o700)
        self.assertTrue(all(call.args[0][:2] == ['sudo', '-n'] for call in run.call_args_list))
        self.assertNotIn('subscription-meter-tunnel', str(run.call_args_list)); self.assertNotIn(TOKEN, str(run.call_args_list))

    def test_setup_changes_nothing_with_a_wrong_token_or_several_accounts(self):
        for token, accounts, message in (('short', [ACCOUNT], 'does not look like'), ('y' * 40, [ACCOUNT], 'HTTP 403'), (TOKEN, [ACCOUNT, 'b' * 32], '--account')):
            self.state['accounts'] = accounts
            with patch.object(tool.getpass, 'getpass', return_value=token), patch.object(tool.subprocess, 'run') as run: self.assertIn(message, self.run_tool('--setup'))
            run.assert_not_called(); self.assertFalse(self.folder.exists())

    def test_units_and_recovery(self):
        service = (ROOT / 'deploy/control-usage-permanent-address.service').read_text()
        self.assertIn('\nUser=coder\n', service)
        self.assertIn('\nConditionPathExists=/home/coder/recovery/permanent-address/settings.json\n', service)
        self.assertIn('\nOnCalendar=minutely\n', (ROOT / 'deploy/control-usage-permanent-address.timer').read_text())
        tunnel = (ROOT / 'deploy/subscription-meter-tunnel.service').read_text()
        metrics = re.search(r"QUICK_TUNNEL = 'http://([\d.:]+)/quicktunnel'", (ROOT / 'scripts/permanent_address.py').read_text())[1]
        self.assertIn('--metrics ' + metrics + ' ', tunnel)
        recovery = (ROOT / 'deploy/recover_workspace.sh').read_text()
        self.assertIn('scripts/permanent_address.py" --show || true', recovery)
        find = re.search(r"\| (grep -oE 'https://\[a-z.*?tail -1)", recovery)[1]
        log = 'INF https://right-name.trycloudflare.com\nERR Post "https://api.trycloudflare.com/tunnel": timeout\n'
        self.assertEqual(subprocess.run(['bash', '-c', find], input=log, capture_output=True, text=True).stdout.strip(), 'https://right-name.trycloudflare.com')


if __name__ == '__main__': unittest.main()
