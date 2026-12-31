import importlib.util
from contextlib import ExitStack
from pathlib import Path
import tempfile
import sys
import unittest
from unittest.mock import patch
from types import SimpleNamespace
import io
import urllib.error
import json
import subprocess
import zipfile
from io import BytesIO

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0,str(ROOT/"scripts"))


def load(name):
    spec = importlib.util.spec_from_file_location(name, ROOT / "scripts" / (name + ".py"))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class DeploymentTests(unittest.TestCase):
    def test_edge_verification_waits_for_two_consecutive_bounded_responses(self):
        deploy=load("blue_green");sha="a"*40;old=b"/assets/releases/"+b"b"*40+b"/app.js"
        expected=b"/assets/releases/"+sha.encode()+b"/app.js"
        class Response:
            status=200
            def __init__(self,body):self.body=body
            def __enter__(self):return self
            def __exit__(self,*args):pass
            def read(self,limit):self.limit=limit;return self.body[:limit]
        now=[0.0]
        def sleep(seconds):now[0]+=seconds
        for bodies in ([old,expected,old,expected,expected],[OSError(),expected,expected],
                       [expected+old,expected,expected],[b"x"*65537,expected,expected]):
            with self.subTest(bodies=len(bodies)):
                now[0]=0
                responses=[v if isinstance(v,Exception) else Response(v) for v in bodies]
                with patch.object(deploy.time,"monotonic",side_effect=lambda:now[0]),patch.object(deploy.time,"sleep",side_effect=sleep),patch.object(deploy.urllib.request,"urlopen",side_effect=responses) as request:
                    deploy.verify_edge(sha)
                    self.assertEqual(request.call_count,len(bodies))
                    self.assertEqual(request.call_args.args[0].get_header("Cache-control"),"no-cache")
        now[0]=0
        with patch.object(deploy.time,"monotonic",side_effect=lambda:now[0]),patch.object(deploy.time,"sleep",side_effect=sleep),patch.object(deploy.urllib.request,"urlopen",return_value=Response(old)) as request:
            with self.assertRaisesRegex(RuntimeError,"deadline"):deploy.verify_edge(sha,timeout=.3)
            self.assertLessEqual(request.call_count,4)
        with self.assertRaises(ValueError):deploy.verify_edge("main")

    def test_failed_switch_requires_verified_restoration(self):
        deploy=load("blue_green");old="a"*40;new="b"*40
        with patch.object(deploy,"reload_edge") as reload,patch.object(deploy,"verify_edge",side_effect=[RuntimeError("candidate failed"),None]) as verify:
            with self.assertRaises(deploy.EdgeRestoredError):deploy.switch_edge("before","candidate",old,new,{})
            self.assertEqual([c.args[0] for c in reload.call_args_list],["candidate","before"])
            self.assertEqual([c.args[0] for c in verify.call_args_list],[new,old])
        with patch.object(deploy,"reload_edge"),patch.object(deploy,"verify_edge",side_effect=[RuntimeError("candidate failed"),RuntimeError("restoration unverified")]):
            with self.assertRaisesRegex(RuntimeError,"restoration unverified") as failure:deploy.switch_edge("before","candidate",old,new,{})
            self.assertNotIsInstance(failure.exception,deploy.EdgeRestoredError)

    def test_failed_deployment_restores_state_only_after_candidate_drain(self):
        for failure_kind in ("restored","unverified","drain_failed"):
            with self.subTest(failure_kind=failure_kind),tempfile.TemporaryDirectory() as folder,ExitStack() as stack:
                deploy=load("blue_green");state=Path(folder);caddy=state/"Caddyfile";caddy.write_text("before")
                (state/"bootstrap.json").write_text('{"verified":true}')
                old={"sha":"a"*40,"image":"sha256:"+"a"*64};new={"sha":"b"*40,"image":"sha256:"+"b"*64}
                (state/"release.json").write_text(json.dumps({"phase":"stable","active":"blue","slots":{"blue":old,"green":new},"previous":{"color":"green","release":new}}))
                stack.enter_context(patch.object(deploy,"STATE",state));stack.enter_context(patch.object(deploy,"CADDY",caddy))
                for name in ("preflight_resources","verify_edge","verify_shared_audit","prepare_image","install_assets","verify_assets","wait_ready"):
                    stack.enter_context(patch.object(deploy,name))
                stack.enter_context(patch.object(deploy,"render_config",return_value="candidate"))
                error=RuntimeError("unverified") if failure_kind=="unverified" else deploy.EdgeRestoredError("restored")
                stack.enter_context(patch.object(deploy,"switch_edge",side_effect=error))
                calls=[]
                stack.enter_context(patch.object(deploy,"api",side_effect=lambda color,action:calls.append(action)))
                stack.enter_context(patch.object(deploy,"compose",side_effect=lambda args,env:calls.append(args[0])))
                def drain(*args):
                    calls.append("wait_drained")
                    if failure_kind=="drain_failed":raise RuntimeError("drain failed")
                stack.enter_context(patch.object(deploy,"wait_drained",side_effect=drain))
                with self.assertRaises(RuntimeError):deploy.deploy(SimpleNamespace(rollback=True,drain_seconds=370))
                manifest=json.loads((state/"release.json").read_text())
                self.assertEqual(manifest["active"],"blue")
                if failure_kind=="restored":
                    self.assertEqual(manifest["phase"],"stable");self.assertNotIn("candidate",manifest)
                    self.assertEqual(calls[-3:],["/drain","wait_drained","stop"])
                else:
                    self.assertEqual(manifest["phase"],"switching");self.assertEqual(manifest["candidate"],"green")
                    self.assertNotIn("stop",calls)

    def test_release_order_uses_actual_git_graph_and_fails_closed(self):
        deploy = load("blue_green")
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            def git(*args):
                return subprocess.run(["git", *args], cwd=root, check=True, capture_output=True, text=True).stdout.strip()
            git("init", "-q")
            git("config", "user.name", "Deployment test")
            git("config", "user.email", "test@example.invalid")
            def commit(message):
                git("commit", "--allow-empty", "-qm", message)
                return git("rev-parse", "HEAD")
            first = commit("first")
            second = commit("second")
            third = commit("third")
            git("checkout", "--detach", first)
            divergent = commit("divergent")
            with patch.object(deploy, "ROOT", root):
                self.assertEqual(deploy.release_order(second, second), "same")
                self.assertEqual(deploy.release_order(third, first), "stale")
                self.assertEqual(deploy.release_order(first, third), "forward")
                with self.assertRaises(RuntimeError): deploy.release_order(third, divergent)
                with self.assertRaises(RuntimeError): deploy.release_order(third, "f" * 40)
                with self.assertRaises(ValueError): deploy.release_order(third, "main")
                for requested in (third, first):
                    state = root / "state"
                    state.mkdir(exist_ok=True)
                    (state / "bootstrap.json").write_text('{"verified": true}')
                    manifest = json.dumps({"phase": "stable", "active": "blue", "slots": {"blue": {"sha": third}}})
                    (state / "release.json").write_text(manifest)
                    args = SimpleNamespace(rollback=False, sha=requested, image="sha256:" + "a" * 64)
                    with patch.object(deploy, "STATE", state), patch.object(deploy, "preflight_resources") as preflight, patch.object(deploy, "prepare_image") as image, patch.object(deploy, "verify_edge") as edge:
                        deploy.deploy(args)
                        preflight.assert_not_called()
                        image.assert_not_called()
                        edge.assert_not_called()
                    self.assertEqual((state / "release.json").read_text(), manifest)
            with patch.object(deploy, "ROOT", root / "missing"):
                with self.assertRaises(RuntimeError): deploy.release_order(first, third)

    def test_immutable_image_types_reject_tags_and_other_registries(self):
        deploy=load("blue_green")
        self.assertTrue(deploy.is_immutable_image("sha256:"+"a"*64))
        self.assertTrue(deploy.is_immutable_image("ghcr.io/vimalyad/vimal-code@sha256:"+"b"*64))
        for image in (None,"latest","vimal-code:latest","ghcr.io/vimalyad/vimal-code:main",
                      "sha256:"+"a"*12,"sha256:"+"A"*64,"other.example/vimal-code@sha256:"+"a"*64):
            with self.subTest(image=image):
                self.assertFalse(deploy.is_immutable_image(image))
                with patch.object(deploy,"run") as run:
                    with self.assertRaises(ValueError):deploy.prepare_image(image,"b"*40)
                    run.assert_not_called()

    def test_local_image_preparation_inspects_exact_id_without_pulling(self):
        deploy=load("blue_green");image="sha256:"+"a"*64;sha="b"*40
        inspected={"Id":image,"Config":{"Labels":{"org.opencontainers.image.revision":sha,"dev.control-usage.audit-contract":"1"}}}
        with patch.object(deploy,"run",return_value=SimpleNamespace(stdout=json.dumps([inspected]))) as run:
            self.assertEqual(deploy.prepare_image(image,sha),inspected)
            run.assert_called_once_with(["docker","image","inspect",image],capture_output=True)
        with patch.object(deploy,"run",side_effect=subprocess.CalledProcessError(1,["docker","image","inspect",image])) as run:
            with self.assertRaises(subprocess.CalledProcessError):deploy.prepare_image(image,sha)
            self.assertEqual(run.call_count,1)
        for changed in ({"Id":"sha256:"+"c"*64},{"Config":{"Labels":{"org.opencontainers.image.revision":"c"*40,"dev.control-usage.audit-contract":"1"}}},
                        {"Config":{"Labels":{"org.opencontainers.image.revision":sha}}}):
            with self.subTest(changed=changed),patch.object(deploy,"run",return_value=SimpleNamespace(stdout=json.dumps([{**inspected,**changed}]))):
                with self.assertRaises(RuntimeError):deploy.prepare_image(image,sha)

    def test_status_of_a_gateway_that_lost_its_lease_is_still_read(self):
        deploy=load("blue_green")
        def refuse(code,body):
            return urllib.error.HTTPError("http://x",code,"",{},io.BytesIO(body))
        status=b'{"active":0,"unsettled":2,"ready":true,"leaseHealthy":false}'
        with tempfile.TemporaryDirectory() as folder,patch.object(deploy,"ROOT",Path(folder)):
            (Path(folder)/"secrets").mkdir();(Path(folder)/"secrets/deploy-token").write_text("t"*40)
            with patch.object(deploy.urllib.request,"urlopen",side_effect=lambda *a,**k:(_ for _ in ()).throw(refuse(503,status))):
                self.assertEqual((deploy.api("blue")["active"],deploy.api("blue")["unsettled"],deploy.api("blue")["ready"]),(0,2,False))
                with self.assertRaisesRegex(RuntimeError,"reconciliation"):deploy.wait_drained("blue",5)
                with self.assertRaises(urllib.error.HTTPError):deploy.api("blue","/drain")
            for code,body in ((503,b"upstream down"),(503,b"[]"),(503,b"{}"),(500,status),(404,b"")):
                with self.subTest(code=code,body=body),patch.object(deploy.urllib.request,"urlopen",side_effect=refuse(code,body)):
                    with self.assertRaises(urllib.error.HTTPError):deploy.api("blue")

    def test_registry_digest_is_pulled_only_when_absent_and_its_revision_checked(self):
        deploy=load("blue_green");sha="b"*40
        inspected=SimpleNamespace(stdout=json.dumps([{"Id":"sha256:"+"c"*64,"Config":{"Labels":{"org.opencontainers.image.revision":sha,"dev.control-usage.audit-contract":"1"}}}]))
        for image in ("ghcr.io/vimalyad/vimal-code@sha256:"+"a"*64,"ghcr.io/vimalkryadav/control-usage@sha256:"+"a"*64):
            inspect,pull=["docker","image","inspect",image],["docker","pull",image]
            absent=subprocess.CalledProcessError(1,inspect)
            with self.subTest(image=image),patch.object(deploy,"run",side_effect=[absent,inspected,inspected]) as run:
                deploy.prepare_image(image,sha,True)
                self.assertEqual([call.args[0] for call in run.call_args_list],[inspect,pull,inspect])
            with self.subTest(present=image),patch.object(deploy,"run",return_value=inspected) as run:
                deploy.prepare_image(image,sha,True)
                self.assertNotIn(pull,[call.args[0] for call in run.call_args_list])
                with self.assertRaises(RuntimeError):deploy.prepare_image(image,"d"*40)

    def test_local_worker_cohort_matches_running_image_id_and_contract(self):
        deploy=load("blue_green");image="sha256:"+"a"*64
        manifest={"audit":{"transport":"kafka","workerImage":image,"contractVersion":1}}
        env=deploy.release_env(manifest)
        self.assertEqual(env["AUDIT_WORKER_IMAGE"],image)
        def inspect(args,**kwargs):
            if "{{.State.Running}}" in args:return SimpleNamespace(stdout="true")
            if "{{.Image}}" in args:return SimpleNamespace(stdout=image)
            if args[:3]==["docker","image","inspect"]:return SimpleNamespace(stdout=json.dumps({"dev.vimal-code.audit-contract":"1"}))
            raise AssertionError("Unexpected Docker operation")
        with patch.object(deploy,"compose",side_effect=[SimpleNamespace(stdout="broker"),SimpleNamespace(stdout="worker")]),patch.object(deploy,"run",side_effect=inspect):
            deploy.verify_shared_audit(manifest,env)
        with self.assertRaises(ValueError):
            deploy.release_env({"slots":{"blue":{"image":"vimal-code:latest","sha":"b"*40}}})

    def test_audit_cohort_defaults_jdbc_and_pins_kafka_worker(self):
        deploy=load("blue_green")
        self.assertEqual(deploy.release_env({})["METER_AUDIT_TRANSPORT"],"jdbc")
        image="ghcr.io/vimalyad/vimal-code@sha256:"+"a"*64
        env=deploy.release_env({"audit":{"transport":"kafka","workerImage":image,"contractVersion":1}})
        self.assertEqual(env["AUDIT_WORKER_IMAGE"],image)
        self.assertEqual(env["METER_AUDIT_KAFKA_BOOTSTRAP_SERVERS"],"audit-kafka:9092")
        with self.assertRaises(ValueError):
            deploy.release_env({"audit":{"transport":"kafka","workerImage":"latest"}})

    def test_route_switch_preserves_allowlist_and_stream_policy(self):
        deploy = load("blue_green")
        initial = (ROOT / "deploy/public-gateway.Caddyfile").read_text()
        first = deploy.render_config(initial, "green", "a" * 40)
        second = deploy.render_config(first, "blue", "b" * 40)
        self.assertNotIn("reverse_proxy app:", first)
        self.assertNotIn("reverse_proxy app-green:", second)
        self.assertEqual(second.count("rewrite * /releases/"), 1)
        self.assertIn("/releases/" + "b" * 40 + "/index.html", second)
        self.assertIn('respond "Not found" 404', second)
        self.assertIn("flush_interval -1", second)
        self.assertNotIn("/internal", second)

    def test_direct_api_routes_are_added_once_to_existing_edge_allowlist(self):
        deploy = load("blue_green")
        template = (ROOT / "deploy/public-gateway.Caddyfile").read_text()
        for endpoint in ("models", "responses", "embeddings"):
            template = template.replace(" /gateway/api/v1/" + endpoint, "").replace(" /gateway/openai/v1/" + endpoint, "")
        render = deploy.render_config(template, "green", "a" * 40)
        render = deploy.render_config(render, "blue", "b" * 40)
        for endpoint in ("models", "responses", "embeddings"):
            self.assertEqual(render.count("/gateway/api/v1/" + endpoint), 1)
        self.assertRegex(render, r"@messages \{\s+method POST\s+path [^\n]* /gateway/api/v1/embeddings")
        self.assertNotIn("/gateway/api/v1/*", render)
        self.assertNotIn("openai-broker", render)
        self.assertNotIn("/gateway/openai/v1/", render)
        with self.assertRaises(ValueError):
            deploy.render_config(template.replace("method POST", "method GET"), "green", "a" * 40)

    def test_release_assets_are_cached_once_and_pages_never(self):
        deploy = load("blue_green")
        template = (ROOT / "deploy/public-gateway.Caddyfile").read_text()
        old = template.replace(deploy.CACHED_ASSETS, deploy.ASSETS)
        self.assertNotIn("immutable", old)
        render = deploy.render_config(deploy.render_config(old, "green", "a" * 40), "blue", "b" * 40)
        self.assertEqual(render.count("immutable"), 1)
        self.assertEqual(render.count('Cache-Control "no-store"'), 1)
        self.assertEqual(render, deploy.render_config(template, "blue", "b" * 40))
        with self.assertRaises(ValueError):
            deploy.with_asset_caching(old.replace("handle /assets/*", "handle /static/*"))

    def release_host(self, stack):
        """A runtime folder, images by name, and an edge that serves the folder as Caddy does."""
        folder = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        deploy, images = load("blue_green"), {}
        static = folder / "src/main/resources/static"
        def run(args, **_):
            if args[1] == "create":
                return SimpleNamespace(stdout=args[2])
            if args[1] == "cp":
                with zipfile.ZipFile(args[3], "w") as jar:
                    for name, content in images[args[2].split(":")[0]].items():
                        jar.writestr("BOOT-INF/classes/" + name, content)
            return SimpleNamespace(stdout="")
        fetched = []
        def urlopen(url, timeout):
            path = url.removeprefix("http://127.0.0.1:8182")
            fetched.append(path)
            return BytesIO((static / path.lstrip("/")).read_bytes())
        stack.enter_context(patch.object(deploy, "RUNTIME_ROOT", folder))
        stack.enter_context(patch.object(deploy, "run", side_effect=run))
        stack.enter_context(patch.object(deploy.urllib.request, "urlopen", side_effect=urlopen))
        return SimpleNamespace(deploy=deploy, images=images, static=static, fetched=fetched)

    @staticmethod
    def image(**scripts):
        tag = '<script type="module" crossorigin src="/assets/react/%s"></script>'
        return {"static/index.html": '<link rel="icon" href="/assets/icon.svg">' + tag % "portal-1.js" + '<link rel="stylesheet" href="/assets/react/style-1.css">',
                "admin/manage.html": tag % "admin-1.js",
                "static/assets/icon.svg": "icon", "static/assets/react/portal-1.js": "portal",
                "static/assets/react/admin-1.js": "admin", "static/assets/react/style-1.css": "style",
                **{"static/assets/react/" + name.replace("_", "-") + ".js": body for name, body in scripts.items()}}

    def test_releases_share_unchanged_files_and_keep_their_own_copy(self):
        with ExitStack() as stack:
            host = self.release_host(stack)
            shared = host.static / "assets/releases/shared/react"
            for sha, image in (("a" * 40, self.image(old_1="old")), ("b" * 40, self.image(new_1="new"))):
                host.images["image"] = image
                host.deploy.verify_assets(sha, host.deploy.install_assets("image", sha))
                page = (host.static / "releases" / sha / "index.html").read_text()
                self.assertIn('src="/assets/releases/shared/react/portal-1.js"', page)
                self.assertIn(f'href="/assets/releases/{sha}/icon.svg"', page)  # verify_edge identifies the release by it
                self.assertEqual((host.static / "assets/releases" / sha / "react/admin-1.js").read_text(), "admin")
            self.assertEqual({f.name for f in shared.iterdir()}, {"portal-1.js", "admin-1.js", "style-1.css", "old-1.js", "new-1.js"})
            self.assertEqual({p for p in host.fetched if "shared" in p},
                             {"/assets/releases/shared/react/" + name for name in ("portal-1.js", "admin-1.js", "style-1.css")})
            self.assertEqual([p.name for p in shared.parent.iterdir()], ["react"])
            self.assertFalse([p for p in shared.parent.parent.iterdir() if p.name.startswith(".")])

    def test_a_retried_release_publishes_the_shared_files_its_first_attempt_missed(self):
        with ExitStack() as stack:
            host = self.release_host(stack)
            host.images["image"] = self.image()
            with patch.object(host.deploy, "share_assets", side_effect=OSError("disk full")), self.assertRaises(OSError):
                host.deploy.install_assets("image", "a" * 40)
            with self.assertRaisesRegex(RuntimeError, "not served"):
                host.deploy.verify_assets("a" * 40, ["admin-1.js"])
            host.deploy.verify_assets("a" * 40, host.deploy.install_assets("image", "a" * 40))

    def test_shared_files_are_never_replaced(self):
        with ExitStack() as stack:
            host = self.release_host(stack)
            host.images["image"] = self.image()
            host.deploy.install_assets("image", "a" * 40)
            host.images["image"] = {**self.image(), "static/assets/react/portal-1.js": "changed"}
            with self.assertRaisesRegex(RuntimeError, "portal-1.js differs"):
                host.deploy.install_assets("image", "b" * 40)
            self.assertEqual((host.static / "assets/releases/shared/react/portal-1.js").read_text(), "portal")

    def test_an_interrupted_copy_leaves_no_partial_shared_file(self):
        with ExitStack() as stack:
            host = self.release_host(stack)
            host.images["image"] = self.image()
            with patch.object(host.deploy.os, "fsync", side_effect=OSError("disk full")), self.assertRaises(OSError):
                host.deploy.install_assets("image", "a" * 40)
            self.assertEqual(list((host.static / "assets/releases/shared/react").iterdir()), [])

    def test_rollback_to_a_release_from_before_shared_files(self):
        with ExitStack() as stack:
            host = self.release_host(stack)
            sha, host.images["image"] = "a" * 40, self.image()
            with patch.object(host.deploy, "release_page", side_effect=lambda html, sha: html.replace("/assets/", f"/assets/releases/{sha}/")):
                host.deploy.install_assets("image", sha)
            host.deploy.verify_assets(sha, host.deploy.install_assets("image", sha))
            self.assertFalse((host.static / "assets/releases/shared").exists())
            self.assertIn(f"/assets/releases/{sha}/react/admin-1.js", host.fetched)
            (host.static / "assets/releases" / sha / "react/admin-1.js").unlink()
            with self.assertRaisesRegex(RuntimeError, "not served"):
                host.deploy.verify_assets(sha, ["admin-1.js"])

    def test_missing_or_wrong_page_assets_stop_a_release_before_any_change(self):
        with ExitStack() as stack:
            host = self.release_host(stack)
            deploy, sha = host.deploy, "b" * 40
            host.images["image"] = self.image()
            names = deploy.install_assets("image", sha)
            with patch.object(deploy.urllib.request, "urlopen", return_value=BytesIO(b"another file")), self.assertRaisesRegex(RuntimeError, "incorrectly"):
                deploy.verify_assets(sha, names)
            with self.assertRaisesRegex(RuntimeError, "no assets"):
                deploy.verify_assets(sha, [])
            state = Path(stack.enter_context(tempfile.TemporaryDirectory()))
            (state / "bootstrap.json").write_text('{"verified":true}')
            release = {"sha": sha, "image": "sha256:" + "b" * 64}
            stable = json.dumps({"phase": "stable", "active": "blue", "slots": {"blue": {"sha": "a" * 40, "image": "sha256:" + "a" * 64}},
                                 "previous": {"color": "green", "release": release}})
            (state / "release.json").write_text(stable)
            stack.enter_context(patch.object(deploy, "STATE", state))
            for name in ("preflight_resources", "verify_edge", "verify_shared_audit", "prepare_image"):
                stack.enter_context(patch.object(deploy, name))
            stack.enter_context(patch.object(deploy, "install_assets", return_value=["missing-1.js"]))
            compose = stack.enter_context(patch.object(deploy, "compose"))
            with self.assertRaisesRegex(RuntimeError, "missing-1.js"):
                deploy.deploy(SimpleNamespace(rollback=True, drain_seconds=370))
            compose.assert_not_called()
            self.assertEqual((state / "release.json").read_text(), stable)

    def test_browser_relay_route_is_added_once_before_the_catch_all(self):
        deploy = load("blue_green")
        template = (ROOT / "deploy/public-gateway.Caddyfile").read_text()
        without = template.replace(deploy.BROWSER_ROUTE, "")
        self.assertNotIn("/browser/*", without)
        render = deploy.render_config(deploy.render_config(without, "green", "a" * 40), "blue", "b" * 40)
        self.assertEqual(render.count("handle /browser/*"), 1)
        self.assertEqual(render.count("reverse_proxy browser-relay:8191"), 1)
        self.assertLess(render.index("handle /browser/*"), render.index('respond "Not found" 404'))
        self.assertEqual(deploy.render_config(template, "green", "a" * 40).count("handle /browser/*"), 1)

    def test_bootstrap_only_pauses_new_gateway_and_auth_routes(self):
        bootstrap=load("bootstrap_blue_green")
        initial=(ROOT/"deploy/public-gateway.Caddyfile").read_text()
        paused=bootstrap.maintenance_config(initial)
        self.assertIn('@bootstrapPause path /gateway/* /portal/api/* /admin/*',paused)
        self.assertIn('header Retry-After "60"',paused)
        self.assertEqual(initial.count('reverse_proxy app:8180'),paused.count('reverse_proxy app:8180'))
        self.assertIn('admin off',paused)

    def test_migration_checksums_and_transaction_lock(self):
        migrate = load("migrate")
        sql = migrate.migration_sql()
        self.assertLess(sql.index("pg_advisory_xact_lock"), sql.index("CREATE TABLE IF NOT EXISTS members"))
        self.assertIn("Migration checksum mismatch", sql)
        self.assertTrue(sql.rstrip().endswith("COMMIT;"))
        self.assertNotIn("CREATE EXTENSION", sql)
        self.assertIn("CREATE EXTENSION", migrate.migration_sql(timescale=True))

    def test_duplicate_migration_versions_rejected(self):
        migrate = load("migrate")
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            target = root / "deploy/migrations"
            target.mkdir(parents=True)
            (target / "V001__first.sql").write_text("SELECT 1;")
            (target / "V001__second.sql").write_text("SELECT 2;")
            with self.assertRaises(ValueError):
                migrate.migration_sql(root)

    def test_release_values_cannot_inject_caddy_directives(self):
        deploy = load("blue_green")
        with self.assertRaises(ValueError):
            deploy.render_config("", "green\nadmin :2019", "a"*40)
        with self.assertRaises(ValueError):
            deploy.render_config("", "green", "../")


if __name__ == "__main__":
    unittest.main()
