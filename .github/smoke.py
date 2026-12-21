"""Run on an isolated, disposable, rooted Android emulator with two release APKs."""
import http.server
import os
import shlex
import subprocess
import sys
import threading
import time

pkg = "com.github.metacubex.clash.hotspot"
fixture = "12345678-1111-4444-8888-123456780161"
root = f"/data/user/0/{pkg}"
db = root + "/databases/profiles"
profile = root + "/files/imported/" + fixture
action = pkg + ".intent.action.REQUEST_UPDATE"
port = 19161
body = b"""mode: rule
log-level: warning
proxies:
  - {name: LOCAL_FIXTURE, type: http, server: 127.0.0.1, port: 19162}
rules:
  - MATCH,DIRECT
"""


def adb(*args):
    return subprocess.check_output(["adb", *args], text=True, timeout=90).strip()


def shell(*args):
    return adb("shell", shlex.join(args))


def launch():
    result = shell("am", "start", "-W", "-n", pkg + "/com.github.kr328.clash.MainActivityAlias")
    assert "Status: ok" in result, result
    time.sleep(5)
    assert shell("pidof", pkg)


class Feed(http.server.BaseHTTPRequestHandler):
    status = 503
    requests = 0

    def log_message(self, *args):
        pass

    def do_GET(self):
        Feed.requests += 1
        self.send_response(Feed.status)
        self.send_header("Content-Type", "application/yaml")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


def trigger(status):
    Feed.status = status
    before = Feed.requests
    shell("am", "broadcast", "-n", pkg + "/com.github.kr328.clash.service.ProfileReceiver",
          "-a", action, "-d", "uuid:" + fixture)
    for _ in range(30):
        time.sleep(1)
        if Feed.requests > before:
            break
    assert Feed.requests > before, "No subscription request"
    time.sleep(4)
    config = shell("cat", profile + "/config.yaml")
    if status == 200:
        assert "LOCAL_FIXTURE" in config, config
        assert shell("sqlite3", db, f"SELECT generation FROM imported WHERE uuid='{fixture}'")
    else:
        assert config == "mode: rule", config
    notifications = shell("dumpsys", "notification", "--noredact").split("Historical notifications")[0]
    lines = [line.strip() for line in notifications.splitlines() if "review-fixture" in line]
    assert lines and all("FAKE_SAMPLE" not in line and "/feed/" not in line for line in lines), lines
    alarms = shell("dumpsys", "alarm")
    key = "tag=*alarm*:" + action
    assert key in alarms
    alarm = alarms.split(key, 1)[1][:400]
    expected = {503: ("+14m", "+15m"), 401: ("+29m", "+30m"), 429: ("+59m", "+1h0m"), 200: ("+1h59m", "+2h0m")}
    assert any(marker in alarm for marker in expected[status]), alarm
    if status == 200:
        assert not any("HTTP " in line for line in lines), lines
    else:
        assert any(f"HTTP {status}" in line for line in lines), lines
    print(status, lines[:2], alarm[:180], flush=True)


if __name__ == "__main__":
    assert os.environ["ANDROID_SERIAL"].startswith("emulator-")
    assert shell("getprop", "ro.kernel.qemu") == "1" and shell("id", "-u") == "0"
    prior, candidate = sys.argv[1:]
    assert "Success" in adb("install", "--no-incremental", "-r", "-g", prior)
    launch()
    uid = shell("stat", "-c", "%u", root + "/files")
    shell("sqlite3", db, "INSERT OR REPLACE INTO imported "
          "(uuid,name,type,source,interval,upload,download,total,expire,createdAt,ageSecretKey) "
          f"VALUES('{fixture}','review-fixture','Url','http://127.0.0.1:{port}/feed/test-only?key=FAKE_SAMPLE',7200000,0,0,0,0,1,NULL);")
    shell("mkdir", "-p", profile)
    adb("shell", f"echo 'mode: rule' > {profile}/config.yaml")
    shell("chown", "-R", f"{uid}:{uid}", root + "/files/imported")
    shell("restorecon", "-RF", root + "/files/imported")
    with http.server.HTTPServer(("127.0.0.1", port), Feed) as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        adb("reverse", f"tcp:{port}", f"tcp:{port}")
        assert "Success" in adb("install", "--no-incremental", "-r", "-g", candidate)
        launch()
        assert shell("cat", profile + "/config.yaml") == "mode: rule"
        assert shell("sqlite3", db, "PRAGMA user_version;") == "3"
        for code in [503, 401, 429, 200]:
            trigger(code)
        print("Signed upgrade and subscription smoke passed")
