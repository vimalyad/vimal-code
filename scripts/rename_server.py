#!/usr/bin/env python3
"""One-time move of the live server from its earlier names (subscription-meter, control-usage) to vimal-code.

    python3 scripts/rename_server.py check    --sha <commit> [--worker-image <image>]   # changes nothing
    python3 scripts/rename_server.py run      --sha <commit> [--worker-image <image>] --yes [--rollback-on-failure]
    python3 scripts/rename_server.py rollback --yes
    python3 scripts/rename_server.py finish   --yes      # later: removes the stopped earlier containers
    python3 scripts/rename_server.py status

Run it from a separate checkout of <commit>, never from the production checkout, which it moves. Each step is recorded
before and after it runs, can be repeated, and has an undo: `run` continues an interrupted move and `rollback` returns
from any point. The captured data stays in the same Docker volumes; they are never copied, created or removed, and two
databases (or two brokers) are never started on one volume. The tunnel process is never stopped.

Kept on purpose: Docker volume names (Docker cannot rename one), the Kafka topic and group (a new one would replay or
skip records), the Drive folder and archive format (existing copies must stay readable), and /run/control-usage-extra
(stored in the database for each account). See docs/server-names.md.
"""
import argparse
from datetime import datetime, timezone
import fcntl
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time

sys.path.insert(0, str(Path(__file__).resolve().parent))
os.environ['VIMAL_CODE_DOCKER_SUDO'] = '1'
import blue_green as bg  # noqa: E402

SOURCE = Path(__file__).resolve().parents[1]
HOME = Path('/home/coder')
RECORD = HOME / 'vimal-code-rename'
UNITS = Path('/etc/systemd/system')
STAMPS = Path('/var/lib/systemd/timers')
OLD, NEW = 'subscription-meter', 'vimal-code'
OLD_UNIT = 'control-usage-'
NEW_UNIT = 'vimal-code-'
TUNNEL = 'subscription-meter-tunnel'
OLD_SLOT, NEW_SLOT = 'control_usage_wal', 'vimal_code_wal'
FOLDERS = [('control-usage-deploy', 'vimal-code-deploy'), ('subscription-meter', 'vimal-code-runtime'),
           ('control-usage-backups', 'vimal-code-backups'), ('control-usage-wal', 'vimal-code-wal'),
           ('control-usage-openai', 'vimal-code-openai'), ('control-usage-archive-work', 'vimal-code-archive-work')]
VOLUMES = {'DATABASE_VOLUME': OLD + '_timescale-data', 'PROMETHEUS_VOLUME': OLD + '_prometheus-data', 'AUDIT_VOLUME': OLD + '_audit-kafka-data'}
# What the server adds to its private .env: data keeps its volumes, and the edge reads its live files from the runtime folder.
SETTINGS = {**VOLUMES, 'RUNTIME_ROOT': str(HOME / 'vimal-code-runtime')}
SHARED = ['timescaledb', 'audit-kafka', 'audit-worker', 'openai-broker', 'browser-relay', 'prometheus', 'public-edge']
# Jobs that may run for an hour; the move waits for the short ones and refuses to start beside these.
LONG_JOBS = ('backup', 'offsite-backup', 'archive', 'restore-check', 'wal-base', 'wal-verify', 'wal-clean')
COUNTS = ("SELECT json_build_object('requests',(SELECT count(*) FROM requests),'request_details',(SELECT count(*) FROM request_details),"
          "'gateway_access',(SELECT count(*) FROM gateway_access),'capture_blobs',(SELECT count(*) FROM capture_blobs),"
          "'request_events',(SELECT count(*) FROM request_events),'members',(SELECT count(*) FROM members),'broker_calls',(SELECT count(*) FROM broker_calls),"
          "'newest',(SELECT id||' '||started_at FROM requests ORDER BY started_at DESC,id DESC LIMIT 1),"
          "'migrations',(SELECT count(*) FROM control_schema_history))")
COMPOSE = ['docker', 'compose', *(x for p in ('public', 'bluegreen', 'audit', 'broker', 'browser') for x in ('--profile', p)),
           '-f', 'compose.yaml', '-f', 'compose.bluegreen.yaml', '-f', 'compose.audit.yaml']


class Problem(RuntimeError):
    """A condition the operator must look at. The message never contains secrets or captured data."""


def say(text):
    print(datetime.now().strftime('%H:%M:%S ') + text, flush=True)


def run(*args, check=True, timeout=120, cwd=None, env=None, input=None):
    result = subprocess.run([str(a) for a in args], capture_output=True, text=True, timeout=timeout, cwd=cwd, env=env, input=input)
    if check and result.returncode:
        raise Problem(' '.join(str(a) for a in args[:6]) + f' failed ({result.returncode}); inspect the local service status')
    return result


def sudo(*args, **options):
    return run('sudo', '-n', *args, **options)


def docker(*args, **options):
    return sudo('docker', *args, **options).stdout.strip()


def systemctl(*args, **options):
    return sudo('systemctl', *args, **options).stdout.strip()


def until(what, test, seconds, every=1.0):
    deadline = time.monotonic() + seconds
    while True:
        value = test()
        if value:
            return value
        if time.monotonic() > deadline:
            raise Problem(f'Waited {seconds} s: {what}')
        time.sleep(every)


def inspect(name, form):
    result = sudo('docker', 'inspect', '--type', 'container', '--format', form, name, check=False)
    return result.stdout.strip() if result.returncode == 0 else None


def running(name):
    return inspect(name, '{{.State.Running}}') == 'true'


def old(service): return f'{OLD}-{service}-1'
def new(service): return f'{NEW}-{service}-1'


def sql(container, query, timeout=120):
    return docker('exec', '-i', container, 'psql', '-XAtq', '-v', 'ON_ERROR_STOP=1', '-U', 'meter', '-d', 'meter', input=query + ';\n', timeout=timeout)


def kafka(container, manifest):
    """Position of the audit topic: {partition: (committed, end, has a consumer)}."""
    audit = manifest['audit']
    text = docker('exec', container, '/opt/kafka/bin/kafka-consumer-groups.sh', '--bootstrap-server', 'audit-kafka:9092', '--describe', '--group', audit['group'])
    rows = [line.split() for line in text.splitlines() if line.split()[:2] == [audit['group'], audit['topic']]]
    if not rows:
        raise Problem('The audit topic or its consumer group was not found')
    return {r[2]: [int(r[3]), int(r[4]), r[6] != '-'] for r in rows}


def tunnel_pid():
    return systemctl('show', TUNNEL + '.service', '-p', 'MainPID', '--value')


def folder(name):
    """Where a folder is now, whichever of its names it has."""
    before, after = next(pair for pair in FOLDERS if name in pair)
    return HOME / after if (HOME / after).is_dir() and not (HOME / after).is_symlink() else HOME / before


def users(volume):
    """Running containers that have this volume open."""
    return docker('ps', '--filter', 'volume=' + volume, '--format', '{{.Names}}').split()


class Move:
    def __init__(self, args):
        self.args = args
        self.file = RECORD / 'state.json'
        self.state = json.loads(self.file.read_text()) if self.file.exists() else {'steps': {}, 'facts': {}}
        self.facts = self.state['facts']

    # ---- record keeping -------------------------------------------------------------------------------------------
    def save(self):
        temporary = self.file.with_suffix('.tmp')
        with temporary.open('w') as output:
            json.dump(self.state, output, indent=1)
            output.flush()
            os.fsync(output.fileno())
        os.replace(temporary, self.file)

    def mark(self, step, status):
        self.state['steps'].setdefault(step, {})[status] = time.time()
        self.state['steps'][step]['status'] = status
        self.save()

    def once(self, key, read):
        """Facts describe the server before the move, so a repeated step must not record them again."""
        if key not in self.facts:
            self.facts[key] = read()
            self.save()
        return self.facts[key]

    def manifest(self):
        return json.loads((folder('vimal-code-deploy') / 'deploy/state/release.json').read_text())

    def use_checkout(self):
        """Point the release helpers at the production checkout, wherever it is now."""
        bg.ROOT = folder('vimal-code-deploy')
        bg.STATE = bg.ROOT / 'deploy/state'
        bg.RUNTIME_ROOT = folder('vimal-code-runtime')
        bg.CADDY = bg.RUNTIME_ROOT / 'deploy/public-gateway.Caddyfile'

    def compose(self, *args, cwd=None, extra=None, timeout=300):
        self.use_checkout()
        manifest = self.manifest()
        env = bg.release_env(manifest)
        env.update(BROKER_IMAGE=manifest['broker']['image'], BROWSER_RELAY_IMAGE=manifest['browser_relay']['image'], **(extra or {}))
        keep = [k for k in env if k.endswith(('_IMAGE', '_RELEASE', '_VOLUME')) or k == 'RUNTIME_ROOT' or k.startswith('METER_AUDIT_')]
        return run('sudo', '-n', '--preserve-env=' + ','.join(keep), *COMPOSE, *args, cwd=cwd or bg.ROOT, env=env, timeout=timeout).stdout

    def start_new(self, service, seconds=120):
        """Create and start one service under its new name, without touching any other."""
        for volume in {'timescaledb': ['DATABASE_VOLUME'], 'audit-kafka': ['AUDIT_VOLUME'], 'prometheus': ['PROMETHEUS_VOLUME']}.get(service, []):
            others = [n for n in users(VOLUMES[volume]) if n != new(service)]
            if others:
                raise Problem(f'{VOLUMES[volume]} is in use by {others}; refusing to start a second {service} on it')
        self.compose('up', '-d', '--no-deps', service)
        state = '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Running}}{{end}}'
        until(service + ' did not become healthy', lambda: inspect(new(service), state) in ('healthy', 'true'), seconds)

    def start_old(self, service, seconds=120):
        for volume in {'timescaledb': ['DATABASE_VOLUME'], 'audit-kafka': ['AUDIT_VOLUME'], 'prometheus': ['PROMETHEUS_VOLUME']}.get(service, []):
            others = [n for n in users(VOLUMES[volume]) if n != old(service)]
            if others:
                raise Problem(f'{VOLUMES[volume]} is in use by {others}; refusing to start a second {service} on it')
        docker('update', '--restart=' + self.facts['restart'][service], old(service))
        if not running(old(service)):
            docker('start', old(service))
        state = '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Running}}{{end}}'
        until(service + ' did not become healthy', lambda: inspect(old(service), state) in ('healthy', 'true'), seconds)

    def stop_old(self, service):
        # Otherwise Docker would start it again beside its replacement after a restart of the host.
        if inspect(old(service), '{{.Name}}') is None:
            return
        docker('update', '--restart=no', old(service))
        if running(old(service)):
            docker('stop', old(service), timeout=420)

    def remove_new(self, service):
        if inspect(new(service), '{{.Name}}') is not None:
            docker('stop', new(service), timeout=420)
            docker('rm', new(service))  # Without -v: named volumes are external and stay either way.

    # ---- checks ---------------------------------------------------------------------------------------------------
    def check(self):
        """Everything that can be known before anything changes. Raises with the full list of problems."""
        bad, good = [], []

        def test(label, operation):
            try:
                detail = operation()
                good.append(label + (f': {detail}' if isinstance(detail, str) else ''))
            except Problem as problem:
                bad.append(f'{label}: {problem}')
            except Exception as failure:
                bad.append(f'{label}: {type(failure).__name__}')

        def need(condition, message):
            if not condition:
                raise Problem(message)

        deploy = HOME / FOLDERS[0][0]
        sha = self.args.sha or ''
        self.use_checkout()

        def folders():
            for before, after in FOLDERS:
                need((HOME / before).is_dir() and not (HOME / before).is_symlink(), f'{before} is missing or a link')
                need(not (HOME / after).exists() and not (HOME / after).is_symlink(), f'{after} already exists')
                need((HOME / before).stat().st_dev == HOME.stat().st_dev, f'{before} is on another disk, so moving it would copy it')

        def commit():
            need(re.fullmatch('[0-9a-f]{40}', sha), 'give the full commit with --sha')
            need(SOURCE.resolve() != deploy.resolve(), 'run this from a separate checkout, not the production one')
            need(run('git', 'rev-parse', 'HEAD', cwd=SOURCE).stdout.strip() == sha, 'this checkout is not at --sha')
            need(run('git', 'cat-file', '-e', sha + '^{commit}', cwd=deploy, check=False).returncode == 0, 'the production checkout has not fetched this commit')
            need(not run('git', 'status', '--porcelain', '--untracked-files=no', cwd=deploy).stdout.strip(), 'the production checkout has local changes')

        def release():
            manifest = self.manifest()
            need(manifest.get('phase') == 'stable', 'a release is unfinished')
            need(manifest.get('audit', {}).get('transport') == 'kafka', 'the audit pipeline is not on Kafka')
            for name in ('deploy.lock', 'receive.lock'):
                path = deploy / 'deploy/state' / name
                if not path.exists():
                    continue
                with path.open('r') as lock:
                    try:
                        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
                    except BlockingIOError:
                        raise Problem('a release is running') from None
            state = bg.api(manifest['active'])
            need(state['ready'] and state['unsettled'] == 0, 'the gateway is not ready, or has records that need reconciliation')
            return manifest['active']

        def containers():
            manifest = self.manifest()
            for service in SHARED + ['app-' + manifest['active']]:
                need(running(old(service)), old(service) + ' is not running')
            taken = docker('ps', '-a', '--filter', 'label=com.docker.compose.project=' + NEW, '--format', '{{.Names}}')
            need(not taken, 'containers with the new names already exist: ' + taken)

        def images():
            manifest = self.manifest()
            wanted = [manifest['slots'][manifest['active']]['image'], manifest['broker']['image'], manifest['browser_relay']['image'], manifest['audit']['workerImage']]
            for image in wanted + ([self.args.worker_image] if self.args.worker_image else []):
                need(sudo('docker', 'image', 'inspect', image, check=False).returncode == 0, 'an image is not on this host: ' + image[:90])
            if self.args.worker_image:
                need(bg.is_immutable_image(self.args.worker_image), '--worker-image must be a digest or full image ID')
                labels = json.loads(docker('image', 'inspect', '--format', '{{json .Config.Labels}}', self.args.worker_image)) or {}
                need(bg.audit_contract(labels) == '1', 'the worker image does not declare audit contract 1')

        def rendered():
            text = self.compose('--env-file', str(deploy / '.env'), 'config', '--format', 'json', cwd=SOURCE, extra=SETTINGS)
            config = json.loads(text)
            need(config['name'] == NEW, 'compose project is ' + config['name'])
            for key, volume in (('timescale-data', 'DATABASE_VOLUME'), ('prometheus-data', 'PROMETHEUS_VOLUME'), ('audit-kafka-data', 'AUDIT_VOLUME')):
                need(config['volumes'][key]['name'] == VOLUMES[volume] and config['volumes'][key].get('external'), key + ' would not reuse the existing volume')
                need(sudo('docker', 'volume', 'inspect', VOLUMES[volume], check=False).returncode == 0, VOLUMES[volume] + ' does not exist')
            edge = {v['target']: v['source'] for v in config['services']['public-edge']['volumes']}
            live = {m['Destination']: m['Source'] for m in json.loads(inspect(old('public-edge'), '{{json .Mounts}}')) if m['Type'] == 'bind'}
            need(edge == {target: self.renamed(source) for target, source in live.items()}, 'the edge would read other files than now')
            audit = self.manifest()['audit']
            need(config['services']['audit-worker']['environment']['METER_AUDIT_KAFKA_TOPIC'] == audit['topic'], 'the audit topic would change')
            need(config['services']['audit-worker']['environment']['METER_AUDIT_KAFKA_GROUP'] == audit['group'], 'the audit group would change')

        def jobs():
            for job in LONG_JOBS:
                need(systemctl('show', OLD_UNIT + job + '.service', '-p', 'ActiveState', '--value') in ('inactive', 'failed'), f'{job} is running; wait for it')
            soon = [t for t in self.timers() if t['next'] and t['next'] - time.time() < 1800 and any(t['name'] == OLD_UNIT + j + '.timer' for j in LONG_JOBS)]
            need(not soon, 'due within 30 minutes: ' + ', '.join(t['name'] for t in soon))

        def protection():
            slot = sql(old('timescaledb'), f"SELECT active FROM pg_replication_slots WHERE slot_name='{OLD_SLOT}'")
            need(slot == 't', 'the continuous backup is not connected')
            report = json.loads((deploy / 'deploy/operations/wal-backup.json').read_text())
            age = time.time() - datetime.fromisoformat(report['lastSuccessAt']).timestamp()
            need(age < 900 and report.get('lastAttemptState') == 'ok', 'the off-site copy of recent changes is late')
            backup = json.loads((deploy / 'deploy/operations/backup-status.json').read_text())
            hours = (time.time() - datetime.fromisoformat(backup['lastSuccessAt']).timestamp()) / 3600
            need(hours < 30, 'the last full backup is too old')
            return f'full backup {hours:.0f} h ago, changes off-site {age:.0f} s ago'

        def audit():
            lag = sum(end - committed for committed, end, _ in kafka(old('audit-kafka'), self.manifest()).values())
            need(lag < 1000, f'{lag} audit records are waiting')
            return f'{lag} waiting'

        def space():
            need(shutil.disk_usage(HOME).free > 20 * 1024**3, 'less than 20 GB free')
            available = int(re.search(r'MemAvailable:\s+(\d+)', Path('/proc/meminfo').read_text())[1]) // 1024
            need(available > 6000, f'only {available} MB of memory available')

        def health():
            report = json.loads((deploy / 'deploy/operations/report.json').read_text())
            need(time.time() - datetime.fromisoformat(report['generatedAt']).timestamp() < 180, 'the health report is old')
            failing = [c['id'] for c in report['checks'] if c['state'] != 'ok' and c['id'] not in self.args.ignore_check]
            need(not failing, 'already failing: ' + ', '.join(failing) + ' (fix, or accept with --ignore-check)')

        def tunnel():
            need(systemctl('is-active', TUNNEL + '.service', check=False) == 'active', 'the tunnel is not running')
            return 'process ' + tunnel_pid() + ', left alone'

        def outsiders():
            """Bind mounts from the folders that move, in containers this script does not recreate."""
            found = []
            for name in docker('ps', '--format', '{{.Names}}').split():
                if name.startswith(OLD + '-') or name == OLD_UNIT + 'wal-receive':
                    continue
                sources = json.loads(inspect(name, '{{json .Mounts}}') or '[]')
                if any(str(m.get('Source', '')).startswith(tuple(str(HOME / b) + '/' for b, _ in FOLDERS)) for m in sources):
                    found.append(name)
            need(not found, 'other containers use these folders: ' + ', '.join(found))

        for label, operation in (('Folders', folders), ('Target commit', commit), ('Release state', release), ('Containers', containers), ('Images', images),
                                 ('New configuration', rendered), ('Scheduled jobs', jobs), ('Backups', protection), ('Audit records', audit),
                                 ('Disk and memory', space), ('Health', health), ('Tunnel', tunnel), ('Other containers', outsiders)):
            test(label, operation)
        for line in good:
            say('ok      ' + line)
        for line in bad:
            say('PROBLEM ' + line)
        if bad:
            raise Problem(f'{len(bad)} checks failed; nothing was changed')

    def timers(self):
        result = []
        for path in sorted(UNITS.glob(OLD_UNIT + '*.timer')):
            shown = dict(line.split('=', 1) for line in systemctl('show', path.name, '-p', 'ActiveState', '-p', 'NextElapseUSecRealtime', '--timestamp=unix').splitlines())
            due = shown.get('NextElapseUSecRealtime', '').lstrip('@')
            result.append({'name': path.name, 'active': shown['ActiveState'] == 'active', 'enabled': systemctl('is-enabled', path.name, check=False) == 'enabled',
                           'next': float(due) if due.replace('.', '').isdigit() else None})
        return result

    # ---- steps ----------------------------------------------------------------------------------------------------
    def do_record(self):
        """Keep what the undo needs: unit files, settings and restart policies."""
        deploy = folder('vimal-code-deploy')
        manifest = self.manifest()
        self.once('active', lambda: manifest['active'])
        self.once('workerImage', lambda: manifest['audit']['workerImage'])
        self.once('sha', lambda: run('git', 'rev-parse', 'HEAD', cwd=deploy).stdout.strip())
        self.once('tunnel', tunnel_pid)
        self.once('timers', self.timers)
        self.once('restart', lambda: {s: re.sub(r':0$', '', inspect(old(s), '{{.HostConfig.RestartPolicy.Name}}:{{.HostConfig.RestartPolicy.MaximumRetryCount}}'))
                                      for s in SHARED + ['app-' + c for c in bg.PORT] if inspect(old(s), '{{.Name}}')})
        self.once('links', lambda: {p.name: os.readlink(p) for p in sorted((deploy / 'secrets').iterdir()) if p.is_symlink()})
        (RECORD / 'units').mkdir(exist_ok=True)
        for path in UNITS.glob(OLD_UNIT + '*'):
            if path.is_file() and not (RECORD / 'units' / path.name).exists():
                shutil.copy2(path, RECORD / 'units' / path.name)
        if not (RECORD / 'env').exists():
            descriptor = os.open(RECORD / 'env', os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
            with os.fdopen(descriptor, 'wb') as output:
                output.write((deploy / '.env').read_bytes())

    def do_pause_jobs(self):
        names = [t['name'] for t in self.facts['timers']]
        systemctl('stop', *[n for n in names if (UNITS / n).exists()])
        services = [n.replace('.timer', '.service') for n in names]
        until('a scheduled job is still running', lambda: all(systemctl('show', s, '-p', 'ActiveState', '--value') in ('inactive', 'failed') for s in services), 300, 2)

    def undo_pause_jobs(self):
        for timer in self.facts['timers']:
            if timer['active']:
                systemctl('start', timer['name'])

    def do_drain(self):
        """The outage starts here: new requests are refused while running ones finish."""
        self.use_checkout()
        active = self.facts['active']
        if not running(old('app-' + active)):
            return
        self.once('outageFrom', time.time)
        bg.api(active, '/drain')
        bg.wait_drained(active, self.args.drain_seconds)

    def undo_drain(self):
        self.use_checkout()
        active = self.facts['active']
        self.start_old('app-' + active)
        def resume():
            try:
                return bg.api(active, '/resume').get('draining') is False
            except OSError:
                return False
        until('the restored gateway did not accept resume', resume, 90)
        bg.wait_ready(active, self.manifest()['slots'][active]['sha'])
        bg.verify_edge(self.manifest()['slots'][active]['sha'], 60)
        self.facts['outageTo'] = time.time()
        self.save()

    def do_stop_apps(self):
        for color in bg.PORT:
            self.stop_old('app-' + color)
        if running(old('audit-worker')):
            until('audit records are still waiting', lambda: all(c == e for c, e, _ in kafka(old('audit-kafka'), self.manifest()).values()), 180, 2)
        for service in ('audit-worker', 'openai-broker', 'browser-relay', 'prometheus'):
            self.stop_old(service)

    def undo_stop_apps(self):
        for service in ('audit-worker', 'openai-broker', 'browser-relay', 'prometheus'):
            self.start_old(service)

    def do_measure(self):
        """Nothing writes now. Record what the new containers must show, and hand the last changes to the backup."""
        if not running(old('timescaledb')):
            return
        database = old('timescaledb')
        self.once('kafka', lambda: kafka(old('audit-kafka'), self.manifest()))
        self.once('system', lambda: sql(database, 'SELECT system_identifier FROM pg_control_system()'))
        self.once('counts', lambda: json.loads(sql(database, COUNTS)))
        self.received(database)
        self.once('lsn', lambda: sql(database, 'SELECT pg_current_wal_flush_lsn()'))
        self.once('slotAt', lambda: sql(database, f"SELECT restart_lsn FROM pg_replication_slots WHERE slot_name='{OLD_SLOT}'"))

    @staticmethod
    def received(database):
        """Close the current file of changes and wait until the backup has all of it."""
        segment = sql(database, 'SELECT pg_walfile_name(pg_switch_wal())')
        until('the continuous backup did not receive the last changes', (folder('vimal-code-wal') / 'incoming' / (segment + '.gz')).exists, 60, .2)

    def do_stop_storage(self):
        if (UNITS / (OLD_UNIT + 'wal-receive.service')).exists():
            systemctl('stop', OLD_UNIT + 'wal-receive.service', timeout=60)
        for service in ('audit-kafka', 'timescaledb'):
            self.stop_old(service)
        if inspect(old('timescaledb'), '{{.State.ExitCode}}') != '0':
            raise Problem('The database did not shut down cleanly; roll back and look at its log')

    def undo_stop_storage(self):
        self.start_old('timescaledb')
        database = old('timescaledb')
        slots = sql(database, 'SELECT slot_name FROM pg_replication_slots').split()
        if OLD_SLOT not in slots:
            if NEW_SLOT not in slots:
                raise Problem('Both backup slots are missing; do not recreate at the current WAL position')
            sql(database, f"SELECT pg_copy_physical_replication_slot('{NEW_SLOT}','{OLD_SLOT}')")
        if NEW_SLOT in slots:
            sql(database, f"SELECT pg_drop_replication_slot('{NEW_SLOT}')")
        systemctl('start', OLD_UNIT + 'wal-receive.service')
        until('the continuous backup did not reconnect', lambda: sql(database, f"SELECT active FROM pg_replication_slots WHERE slot_name='{OLD_SLOT}'") == 't', 60)
        self.start_old('audit-kafka')

    def do_folders(self):
        for before, after in FOLDERS:
            source, target = HOME / before, HOME / after
            if not source.is_symlink() and source.is_dir():
                if target.exists() or target.is_symlink():
                    raise Problem(f'Both {before} and {after} exist')
                os.rename(source, target)
            if not source.is_symlink():
                source.symlink_to(after)  # Relative; keeps anything that still uses the earlier path working.
        self.link_secrets(lambda target: self.renamed(target))

    def undo_folders(self):
        for before, after in FOLDERS:
            source, target = HOME / before, HOME / after
            if source.is_symlink():
                source.unlink()
            if target.is_dir() and not source.exists():
                os.rename(target, source)
        self.link_secrets(lambda target: target)

    @staticmethod
    def renamed(path):
        for before, after in FOLDERS:
            if path == str(HOME / before) or path.startswith(str(HOME / before) + '/'):
                return str(HOME / after) + path[len(str(HOME / before)):]
        return path

    def link_secrets(self, change):
        directory = folder('vimal-code-deploy') / 'secrets'
        for name, target in self.facts['links'].items():
            wanted = change(target)
            if os.readlink(directory / name) != wanted:
                temporary = directory / ('.' + name + '.link')
                temporary.unlink(missing_ok=True)
                temporary.symlink_to(wanted)
                os.replace(temporary, directory / name)
            if not (directory / name).exists():
                raise Problem('A secret link points nowhere: ' + name)

    def write_settings(self, content):
        path = folder('vimal-code-deploy') / '.env'
        temporary = path.with_name('.env.tmp')
        descriptor = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(descriptor, 'wb') as output:
            output.write(content)
            output.flush()
            os.fsync(output.fileno())
        os.replace(temporary, path)

    def do_checkout(self):
        run('git', 'checkout', '--quiet', '--detach', self.state['sha'], cwd=folder('vimal-code-deploy'))
        saved = (RECORD / 'env').read_bytes()
        self.write_settings(saved.rstrip(b'\n') + b'\n' + ''.join(f'{k}={v}\n' for k, v in SETTINGS.items()).encode())

    def undo_checkout(self):
        run('git', 'checkout', '--quiet', '--detach', self.facts['sha'], cwd=folder('vimal-code-deploy'))
        self.write_settings((RECORD / 'env').read_bytes())

    def do_units(self):
        for timer in self.facts['timers']:
            if (UNITS / timer['name']).exists():
                systemctl('disable', timer['name'])
            # systemd remembers when a daily or weekly job last ran by unit name; without this a missed run would be skipped.
            before, after = STAMPS / ('stamp-' + timer['name']), STAMPS / ('stamp-' + timer['name'].replace(OLD_UNIT, NEW_UNIT))
            if sudo('test', '-e', before, check=False).returncode == 0:
                sudo('cp', '-p', before, after)
        if (UNITS / (OLD_UNIT + 'wal-receive.service')).exists():
            systemctl('disable', OLD_UNIT + 'wal-receive.service')
        for path in UNITS.glob(OLD_UNIT + '*'):
            if (RECORD / 'units' / path.name).exists():
                sudo('rm', path)
        # A setting only: systemd reads it if the tunnel ever restarts by itself, and does not touch the running process.
        sudo('mkdir', '-p', UNITS / (TUNNEL + '.service.d'))
        sudo('tee', UNITS / (TUNNEL + '.service.d') / 'folder.conf', input='[Service]\nWorkingDirectory=/home/coder\n')
        run('bash', '-c', 'set -euo pipefail; . deploy/install_units.sh; install_units', cwd=folder('vimal-code-deploy'))

    def undo_units(self):
        for path in list(UNITS.glob(NEW_UNIT + '*')):
            if path.name.endswith(('.timer', 'wal-receive.service')):
                systemctl('disable', '--now', path.name, check=False)
            sudo('rm', path)
        sudo('rm', '-f', UNITS / (TUNNEL + '.service.d') / 'folder.conf')
        for path in (RECORD / 'units').iterdir():
            sudo('install', '-m', '0644', path, UNITS / path.name)
        systemctl('daemon-reload')
        systemctl('enable', OLD_UNIT + 'wal-receive.service', *[t['name'] for t in self.facts['timers'] if t['enabled']])

    def do_database(self):
        self.start_new('timescaledb')
        database = new('timescaledb')
        if sql(database, 'SELECT system_identifier FROM pg_control_system()') != self.facts['system']:
            raise Problem('This is not the same database')
        counts = json.loads(sql(database, COUNTS))
        # The gateway may have written more only if this step is being repeated after it started.
        later = 'apps' in self.state['steps']
        if any((counts[k] < v if later and isinstance(v, int) else counts[k] != v) for k, v in self.facts['counts'].items() if not (later and k == 'newest')):
            raise Problem(f"Row counts differ: before {self.facts['counts']}, now {counts}")
        slots = sql(database, 'SELECT slot_name FROM pg_replication_slots').split()
        if NEW_SLOT not in slots:
            # A copy keeps the same position, so the server holds every change the backup has not received yet.
            sql(database, f"SELECT pg_copy_physical_replication_slot('{OLD_SLOT}','{NEW_SLOT}')")
        systemctl('enable', '--now', NEW_UNIT + 'wal-receive.service')
        until('the continuous backup did not reconnect', lambda: sql(database, f"SELECT active FROM pg_replication_slots WHERE slot_name='{NEW_SLOT}'") == 't', 60)
        self.received(database)
        if sql(database, f"SELECT restart_lsn >= '{self.facts['slotAt']}'::pg_lsn FROM pg_replication_slots WHERE slot_name='{NEW_SLOT}'") != 't':
            raise Problem('The new backup slot has not reached its recorded position')
        if OLD_SLOT in slots:
            sql(database, f"SELECT pg_drop_replication_slot('{OLD_SLOT}')")  # An unused slot would hold back up to 20 GB.
        say(f'        same database, {counts["requests"]} requests, newest unchanged, backup streaming from {self.facts["slotAt"]}')

    def undo_database(self):
        systemctl('stop', NEW_UNIT + 'wal-receive.service', check=False, timeout=60)
        self.remove_new('timescaledb')

    def do_kafka(self):
        self.start_new('audit-kafka', 180)
        def observe():
            try:
                return kafka(new('audit-kafka'), self.manifest())
            except Problem:
                return None
        now = until('Kafka consumer offsets unavailable', observe, 90)
        for partition, (committed, end, _) in self.facts['kafka'].items():
            if now.get(partition, [-1, -1])[0] < committed or now[partition][1] < end:
                raise Problem(f'Audit positions went back in partition {partition}: before {committed}/{end}, now {now.get(partition)}')
        say(f'        positions {self.facts["kafka"]} -> {now}')

    def undo_kafka(self): self.remove_new('audit-kafka')

    def do_worker(self):
        self.set_worker(self.facts['targetWorkerImage'])
        self.start_new('audit-worker')
        until('the audit worker did not take over its position', lambda: all(c == e and member for c, e, member in kafka(new('audit-kafka'), self.manifest()).values()), 90, 1)

    def undo_worker(self):
        self.remove_new('audit-worker')
        self.set_worker(self.facts['workerImage'])

    def set_worker(self, image):
        path = folder('vimal-code-deploy') / 'deploy/state/release.json'
        manifest = json.loads(path.read_text())
        if manifest['audit']['workerImage'] != image:
            manifest['audit']['workerImage'] = image
            bg.write_json(path, manifest)

    def do_apps(self):
        for service in ('openai-broker', 'browser-relay'):
            self.start_new(service)
        active = self.facts['active']
        self.compose('up', '-d', '--no-deps', 'app-' + active)
        bg.wait_ready(active, self.manifest()['slots'][active]['sha'])

    def undo_apps(self):
        for service in ['app-' + c for c in bg.PORT] + ['browser-relay', 'openai-broker']:
            self.remove_new(service)

    def do_edge(self):
        """Port 8182 belongs to one container at a time. The outage ends here."""
        self.stop_old('public-edge')
        self.start_new('public-edge')
        bg.verify_edge(self.manifest()['slots'][self.facts['active']]['sha'], 60)
        self.facts['outageTo'] = time.time()
        self.save()

    def undo_edge(self):
        self.remove_new('public-edge')
        self.start_old('public-edge')
        self.remove_new('prometheus')

    def do_jobs(self):
        self.start_new('prometheus')
        self.use_checkout()
        self.release_lock.close()  # The audit clean-up below takes this lock itself.
        names = [t['name'].replace(OLD_UNIT, NEW_UNIT) for t in self.facts['timers'] if t['enabled']]
        missing = [n for n in names if not (UNITS / n).exists()]
        if missing:
            raise Problem('No replacement was installed for ' + ', '.join(missing))
        for job in ('wal-ship', 'backup-capacity', 'audit-maintenance', 'offsite-backup'):
            systemctl('start', NEW_UNIT + job + '.service', timeout=900)
        systemctl('enable', '--now', *names)
        # Prometheus needs a few readings before the health checks have something to look at.
        until('the health report did not turn green', self.healthy, 240, 10)

    def healthy(self):
        systemctl('start', NEW_UNIT + 'monitor.service', check=False)
        report = json.loads((bg.ROOT / 'deploy/operations/report.json').read_text())
        self.failing = [c['id'] for c in report['checks'] if c['state'] != 'ok']
        return not [c for c in self.failing if c not in self.args.ignore_check]

    def undo_jobs(self):
        names = [p.name for p in UNITS.glob(NEW_UNIT + '*.timer')]
        if names:
            systemctl('disable', '--now', *names, check=False)
            until('a replacement job is still running', lambda: all(systemctl('show', n.replace('.timer', '.service'), '-p', 'ActiveState', '--value') in ('inactive','failed') for n in names), 300)

    def do_verify(self):
        database = new('timescaledb')
        counts = json.loads(sql(database, COUNTS))
        short = [k for k, v in self.facts['counts'].items() if isinstance(v, int) and counts[k] < v]
        if short:
            raise Problem('Fewer rows than before the move: ' + ', '.join(short))
        if tunnel_pid() != self.facts['tunnel']:
            raise Problem('The tunnel process changed; check the public address')
        still = docker('ps', '--filter', 'label=com.docker.compose.project=' + OLD, '--format', '{{.Names}}')
        if still:
            raise Problem('Still running under the earlier name: ' + still)
        # Watchers outside this host still read the report under the earlier path.
        report = json.loads((HOME / FOLDERS[0][0] / 'deploy/operations/report.json').read_text())
        if time.time() - datetime.fromisoformat(report['generatedAt']).timestamp() > 300:
            raise Problem('The health report under the earlier path is not fresh')
        for key, volume in VOLUMES.items():
            if len(users(volume)) != 1:
                raise Problem(f'{volume} is open in {users(volume)}')
        say(f'        rows before {self.facts["counts"]}')
        say(f'        rows now    {counts}')
        say(f'        audit positions {kafka(new("audit-kafka"), self.manifest())}; tunnel process {self.facts["tunnel"]} unchanged')

    STEPS = ['record', 'pause_jobs', 'drain', 'stop_apps', 'measure', 'stop_storage', 'folders', 'checkout', 'units',
             'database', 'kafka', 'worker', 'apps', 'edge', 'jobs', 'verify']

    # ---- commands -------------------------------------------------------------------------------------------------
    def lock_releases(self):
        """Held for the whole run, so that no release starts in between. It follows the folder when that moves."""
        root = folder('vimal-code-deploy') / 'deploy/state'
        self.receive_lock = (root / 'receive.lock').open('a')
        self.release_lock = (root / 'deploy.lock').open('a')
        for lock in (self.receive_lock, self.release_lock):
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)

    def forward(self):
        if self.state.get('result') == 'moved':
            self.times()
            return
        if self.state.get('result') == 'rolled back':
            raise Problem(f'An earlier attempt was rolled back. Move {RECORD} aside to start again')
        if not self.state['steps']:
            self.check()
            self.state['sha'] = self.args.sha
        elif self.args.sha != self.state['sha']:
            raise Problem('An unfinished move uses another commit: ' + self.state['sha'])
        self.lock_releases()
        self.once('targetWorkerImage', lambda: self.args.worker_image or self.manifest()['audit']['workerImage'])
        if self.args.worker_image and self.args.worker_image != self.facts['targetWorkerImage']:
            raise Problem('Worker image differs from the one recorded before cutover')
        for step in self.STEPS:
            if self.state['steps'].get(step, {}).get('status') == 'done':
                continue
            say(f'step    {step}: ' + ((getattr(self, 'do_' + step).__doc__ or '').split('\n')[0] or step.replace('_', ' ')))
            self.mark(step, 'started')
            getattr(self, 'do_' + step)()
            self.mark(step, 'done')
            if step == self.args.stop_after:
                raise Problem('Stopped after ' + step + ' as asked')
        self.state['result'] = 'moved'
        self.save()
        self.times()

    def back(self):
        if not self.state['steps']:
            raise Problem('Nothing to roll back')
        if self.state.get('result') == 'rolled back':
            self.times()
            return
        if self.state.get('finished'):
            raise Problem('The earlier containers were removed; this move can no longer be rolled back')
        self.lock_releases()
        self.use_checkout()
        if 'outageTo' in self.facts and 'rollbackFrom' not in self.facts:
            self.facts['rollbackFrom'] = time.time()
            self.save()
        active = self.facts.get('active')
        if active and running(new('app-' + active)):
            bg.api(active, '/drain')
            bg.wait_drained(active, self.args.drain_seconds)
        for step in reversed(self.STEPS):
            if self.state['steps'].get(step, {}).get('status') in ('started', 'done'):
                undo = getattr(self, 'undo_' + step, None)
                if undo and (step not in ('drain', 'pause_jobs') or 'timers' in self.facts):
                    say('undo    ' + step)
                    undo()
                self.mark(step, 'undone')
        if tunnel_pid() != self.facts.get('tunnel', tunnel_pid()):
            raise Problem('The tunnel process changed; check the public address')
        self.state['result'] = 'rolled back'
        self.save()
        self.times()

    def times(self):
        for step, times in self.state['steps'].items():
            if 'done' in times:
                say(f'        {step}: {times["done"] - times["started"]:.1f} s')
        if 'outageTo' in self.facts and 'outageFrom' in self.facts:
            say(f'outage  {self.facts["outageTo"] - self.facts.get("rollbackFrom", self.facts["outageFrom"]):.0f} s')
        say('result  ' + self.state['result'])

    def finish(self):
        """After a few quiet days: remove the stopped earlier containers and their network. Volumes stay."""
        if self.state.get('result') != 'moved':
            raise Problem('The move is not complete')
        if docker('ps', '--filter', 'label=com.docker.compose.project=' + OLD, '--format', '{{.Names}}'):
            raise Problem('An earlier container is running')
        before = docker('volume', 'ls', '-q')
        for name in docker('ps', '-a', '--filter', 'label=com.docker.compose.project=' + OLD, '--format', '{{.Names}}').split():
            docker('rm', name)
        sudo('docker', 'network', 'rm', OLD + '_default', check=False)
        if docker('volume', 'ls', '-q') != before:
            raise Problem('The list of volumes changed')
        self.state['finished'] = time.time()
        self.save()
        say('Removed the earlier containers. The links with the earlier folder names stay until nothing uses them: ' + ', '.join(b for b, _ in FOLDERS))


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('action', choices=('check', 'run', 'rollback', 'finish', 'status'))
    parser.add_argument('--sha', help='commit that this checkout and the server end up on')
    parser.add_argument('--worker-image', help='also move the audit worker to this image')
    parser.add_argument('--yes', action='store_true', help='required for anything that changes the server')
    parser.add_argument('--rollback-on-failure', action='store_true', help='if anything fails before the gateway is back, return at once')
    parser.add_argument('--drain-seconds', type=int, default=370)
    parser.add_argument('--stop-after', choices=Move.STEPS, help='stop after this step; `run` again continues')
    parser.add_argument('--ignore-check', action='append', default=[], help='health check that was already failing before the move')
    args = parser.parse_args(argv)
    if args.action == 'run' and (RECORD / 'state.json').exists() and not args.sha:
        args.sha = Move(args).state.get('sha')
    if args.action in ('run', 'rollback', 'finish') and not args.yes:
        raise SystemExit('This changes the live server. Add --yes to go ahead, or use `check`.')
    if args.action in ('check', 'status'):
        move = Move(args)
        if args.action == 'status':
            print(json.dumps(move.state, indent=1))
            return
        try:
            move.check()
        except Problem as problem:
            raise SystemExit(str(problem)) from None
        say('All checks passed. Steps: ' + ', '.join(Move.STEPS) + '. Nothing was changed.')
        return
    os.umask(0o022)  # The checkout and unit files must stay readable by the containers that mount them.
    RECORD.mkdir(mode=0o700, exist_ok=True)
    with (RECORD / 'lock').open('a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        move = Move(args)
        try:
            {'run': move.forward, 'rollback': move.back, 'finish': move.finish}[args.action]()
        except (Exception, KeyboardInterrupt) as failure:
            say('FAILED  ' + (str(failure) or type(failure).__name__))
            if args.action == 'run' and args.rollback_on_failure and move.state['steps'] and 'outageTo' not in move.facts:
                move.back()
            elif move.state['steps']:
                say('Nothing more was changed. `run` with the same options continues; `rollback --yes` returns to the earlier names.')
            raise SystemExit(1) from None


if __name__ == '__main__':
    main()
