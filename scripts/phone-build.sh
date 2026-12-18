#!/data/data/com.termux/files/usr/bin/bash
# Usage (inside Termux): bash phone-build.sh daemon | setup | watch | once | assets
set -euo pipefail
REPO_URL=https://github.com/888znq/selfpatch-apk.git
SRC=$HOME/selfpatch-apk
SDK=$HOME/android-sdk
GRADLE=$HOME/gradle-8.7/bin/gradle
STATUS_FILE=/data/local/tmp/selfpatch-local-status.json
LKG_REMOTE=/data/local/tmp/selfpatch-last-good.apk
PID_FILE=$HOME/.phone-build-daemon.pid
PORT=18765
export ANDROID_HOME=$SDK
export JAVA_HOME=$PREFIX/lib/jvm/java-17-openjdk
export TMPDIR=${TMPDIR:-$PREFIX/tmp}
ME=$HOME/phone-build.sh
PY_BIN=$(command -v python3 || command -v python)

rish() {
  RISH_APPLICATION_ID=com.termux /system/bin/app_process \
    -Djava.class.path="$HOME/rish_shizuku.dex" /system/bin \
    --nice-name=rish rikka.shizuku.shell.ShizukuShellLoader "$@"
}

wait_shizuku() {
  local out
  while true; do
    out=$(rish -c id </dev/null 2>&1 || true)
    [[ $out == *uid=2000* ]] && break
    echo "Waiting for Shizuku: tap Allow, or enable Termux inside the Shizuku app."
    sleep 5
  done
}

setup() {
  wait_shizuku
  termux-wake-lock || true
  pkg update -y </dev/null
  apt-get -y -o Dpkg::Options::=--force-confnew full-upgrade </dev/null
  pkg install -y openjdk-17 git curl unzip aapt2 python python-pip </dev/null
  pip install pyyaml

  if [ ! -x "$GRADLE" ]; then
    curl -fL -o "$TMPDIR/gradle.zip" https://services.gradle.org/distributions/gradle-8.7-bin.zip
    unzip -qo "$TMPDIR/gradle.zip" -d "$HOME"
  fi
  if [ ! -x "$SDK/cmdline-tools/latest/bin/sdkmanager" ]; then
    curl -fL -o "$TMPDIR/cli.zip" https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip
    mkdir -p "$SDK/cmdline-tools"
    unzip -qo "$TMPDIR/cli.zip" -d "$SDK/cmdline-tools"
    rm -rf "$SDK/cmdline-tools/latest"
    mv "$SDK/cmdline-tools/cmdline-tools" "$SDK/cmdline-tools/latest"
  fi
  local sm=$SDK/cmdline-tools/latest/bin/sdkmanager
  (yes || true) | "$sm" --licenses >/dev/null
  "$sm" "platforms;android-34" "build-tools;34.0.0"

  mkdir -p "$HOME/.gradle"
  cat > "$HOME/.gradle/gradle.properties" <<PROPS
android.aapt2FromMavenOverride=$PREFIX/bin/aapt2
org.gradle.jvmargs=-Xmx2048m -XX:MaxMetaspaceSize=512m
org.gradle.caching=true
org.gradle.parallel=true
org.gradle.vfs.watch=true
PROPS

  [ -d "$SRC/.git" ] || git clone "$REPO_URL" "$SRC"
  echo "sdk.dir=$SDK" > "$SRC/local.properties"
}

prepare_assets() {
  cd "$SRC"
  "$PY_BIN" - > "$TMPDIR/kws.sh" <<'PY'
import os, sys, yaml
wf = yaml.safe_load(open('.github/workflows/build-apk.yml', encoding='utf-8'))
for step in wf['jobs']['build']['steps']:
    if step.get('name', '').startswith('Prepare Tier 0'):
        lines = [l for l in step['run'].splitlines() if 'pip install' not in l]
        print('\n'.join(lines).replace('/tmp/', os.environ['TMPDIR'] + '/'))
        break
else:
    sys.exit('Voice engine step not found in build-apk.yml')
PY
  local hash
  hash=$(sha256sum "$TMPDIR/kws.sh" | cut -d' ' -f1)
  if [ "$(cat "$HOME/.kws_hash" 2>/dev/null || true)" != "$hash" ] ||
     [ ! -f app/src/main/assets/tier0_kws/encoder.onnx ] ||
     [ ! -f app/libs/sherpa-onnx-2.0.3.aar ]; then
    rm -rf "$TMPDIR/t0kws"
    bash "$TMPDIR/kws.sh"
    rm -rf "$TMPDIR/t0kws"
    echo "$hash" > "$HOME/.kws_hash"
  fi
}

install_apk_cli() {
  local apk=$1 remote=/data/local/tmp/selfpatch-phone.apk out
  wait_shizuku
  cat "$apk" | rish -c "cat > $remote"
  out=$(rish -c "pm install -r -g $remote || pm install -r -d -g $remote" </dev/null 2>&1 || true)
  echo "$out"
  [[ $out == *Success* ]] || return 1
  local rearm
  rearm=$(cat <<'SH'
S=com.selfpatch.app/com.selfpatch.app.MyAccessibilityService
cur=$(settings get secure enabled_accessibility_services)
case ":$cur:" in
  *":$S:"*) ;;
  *) if [ -z "$cur" ] || [ "$cur" = null ]; then new=$S; else new="$cur:$S"; fi
     settings put secure enabled_accessibility_services "$new"
     settings put secure accessibility_enabled 1 ;;
esac
rm -f /data/local/tmp/selfpatch-phone.apk
am start -n com.selfpatch.app/com.selfpatch.app.MainActivity
SH
)
  rish -c "$rearm" </dev/null
}

once() {
  cd "$SRC"
  local sha start=$SECONDS
  sha=$(git rev-parse HEAD)
  echo "Building ${sha:0:7}..."
  prepare_assets
  "$GRADLE" assembleRelease \
    -x lintVitalAnalyzeRelease \
    -x lintVitalReportRelease \
    -x lintVitalRelease \
    -PverCode=$(($(date +%s) / 60)) \
    -PverName="1.0.local-${sha:0:7}" \
    -PbuildCommitSha="$sha"
  echo "Built in $((SECONDS - start))s. Installing..."
  install_apk_cli app/build/outputs/apk/release/app-release.apk
  echo "Done: ${sha:0:7} installed in $((SECONDS - start))s total."
}

watch_loop() {
  termux-wake-lock || true
  local remote
  echo "Watching GitHub for new commits (legacy mode)."
  while true; do
    remote=$(git -C "$SRC" ls-remote origin refs/heads/main 2>/dev/null | cut -f1) || remote=""
    if [ -n "$remote" ] && [ "$remote" != "$(cat "$HOME/.last_sha" 2>/dev/null || true)" ]; then
      echo "$remote" > "$HOME/.last_sha"
      git -C "$SRC" fetch -q origin main
      git -C "$SRC" reset -q --hard origin/main
      bash "$ME" once || echo "FAILED."
    fi
    sleep 5
  done
}

daemon() {
  termux-wake-lock || true
  if [ -f "$PID_FILE" ]; then
    local old_pid
    old_pid=$(cat "$PID_FILE" 2>/dev/null || true)
    if [ -n "$old_pid" ] && kill -0 "$old_pid" 2>/dev/null; then
      if curl -sf --max-time 2 "http://127.0.0.1:${PORT}/hot-manifest" >/dev/null 2>&1; then
        echo "Daemon already running (pid=$old_pid)."
        exit 0
      fi
    fi
  fi
  echo "$$" > "$PID_FILE"
  mkdir -p "$TMPDIR"
  [ -f "$SRC/local.properties" ] || echo "sdk.dir=$SDK" > "$SRC/local.properties"
  exec "$PY_BIN" -u - "$SRC" "$HOME" "$GRADLE" "$ME" "$STATUS_FILE" "$LKG_REMOTE" "$PORT" <<'PY_DAEMON'
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

SRC, HOME, GRADLE, ME, STATUS_FILE, LKG_REMOTE, PORT_S = sys.argv[1:8]
PORT = int(PORT_S)
REPO_URL = "https://github.com/888znq/selfpatch-apk.git"
RISH_DEX = os.path.join(HOME, "rish_shizuku.dex")
LKG_LOCAL = os.path.join(HOME, "last-good.apk")
LKG_SHA_FILE = os.path.join(HOME, ".last_good_sha")
HOT_MANIFEST_FILE = os.path.join(HOME, ".hot_manifest.json")
ASSETS_PREFIX = "app/src/main/assets/"
APK_REL = os.path.join("app", "build", "outputs", "apk", "release", "app-release.apk")
REVERT_FLAG = "/data/local/tmp/selfpatch-reverted-flag"
CODE_EXT = (".kt", ".kts", ".xml", ".js", ".html", ".css", ".json", ".yml", ".properties", ".sh")
START_TS = time.time()

build_lock = threading.Lock()
state_lock = threading.Lock()
push_lock = threading.Lock()
hot_lock = threading.Lock()
active_proc = None
cancel_requested = False
last_built_sha = ""
last_mirror_key = ""

build_state = {
    "sha": "",
    "state": "idle",
    "mode": "build",
    "pct": 0,
    "step": "Ready",
    "error": "",
    "startedTs": 0,
    "ts": int(time.time()),
}

push_state = {
    "state": "idle",
    "sha": "",
    "error": "",
    "ts": int(time.time()),
}

def load_hot_manifest():
    try:
        with open(HOT_MANIFEST_FILE, "r", encoding="utf-8") as f:
            obj = json.load(f)
            if isinstance(obj, dict) and isinstance(obj.get("files"), dict):
                return {"gen": int(obj.get("gen", 0)), "sha": str(obj.get("sha", "")), "files": dict(obj["files"])}
    except Exception:
        pass
    return {"gen": 0, "sha": "", "files": {}}

hot_state = load_hot_manifest()

def save_hot_manifest_locked():
    try:
        tmp = HOT_MANIFEST_FILE + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(hot_state, f)
        os.replace(tmp, HOT_MANIFEST_FILE)
    except Exception:
        pass

def file_sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            b = f.read(65536)
            if not b:
                break
            h.update(b)
    return h.hexdigest()

def needs_apk_build(paths):
    for p in paths:
        norm = str(p or "").replace("\\", "/").lstrip("/")
        if not norm:
            continue
        if norm.startswith(ASSETS_PREFIX):
            continue
        if norm.startswith("scripts/") or norm.startswith(".github/"):
            continue
        if norm.endswith((".md", ".txt")):
            continue
        return True
    return False

def read_text(path):
    try:
        with open(path, "r", encoding="utf-8") as f:
            return f.read().strip()
    except Exception:
        return ""

def git(args, check=False, timeout=60, env=None):
    return subprocess.run(
        ["git", "-C", SRC] + args,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=timeout,
        env=env,
        check=check,
    )

def git_out(args, default=""):
    try:
        r = git(args, timeout=20)
        return r.stdout.strip() if r.returncode == 0 else default
    except Exception:
        return default

def rish(cmd, input_bytes=None, input_file=None, timeout=60):
    env = dict(os.environ)
    env["RISH_APPLICATION_ID"] = "com.termux"
    argv = [
        "/system/bin/app_process",
        f"-Djava.class.path={RISH_DEX}",
        "/system/bin",
        "--nice-name=rish",
        "rikka.shizuku.shell.ShizukuShellLoader",
        "-c",
        cmd,
    ]
    try:
        if input_file is not None:
            with open(input_file, "rb") as f:
                r = subprocess.run(argv, stdin=f, capture_output=True, timeout=timeout, env=env)
        else:
            r = subprocess.run(argv, input=input_bytes, capture_output=True, timeout=timeout, env=env)
        return r.returncode, r.stdout.decode("utf-8", "replace"), r.stderr.decode("utf-8", "replace")
    except Exception as e:
        return 1, "", str(e)

shizuku_cache = {"ready": False, "ts": 0.0, "inflight": False}
shizuku_cache_lock = threading.Lock()

def shizuku_ready():
    rc, out, _ = rish("id", timeout=4)
    ok = rc == 0 and "uid=2000" in out
    with shizuku_cache_lock:
        shizuku_cache["ready"] = ok
        shizuku_cache["ts"] = time.time()
        shizuku_cache["inflight"] = False
    return ok

def refresh_shizuku_async():
    with shizuku_cache_lock:
        if shizuku_cache["inflight"]:
            return
        shizuku_cache["inflight"] = True
    def worker():
        shizuku_ready()
    threading.Thread(target=worker, daemon=True).start()

def shizuku_ready_cached(max_age=15.0):
    now = time.time()
    with shizuku_cache_lock:
        val = shizuku_cache["ready"]
        age = now - shizuku_cache["ts"]
    if age > max_age:
        refresh_shizuku_async()
    return val

def broadcast_hot_push(sha, asset_files, gen):
    def fire():
        short = (sha or "")[:7]
        csv = ",".join(asset_files[:12]).replace("'", "").replace('"', "")
        cmd = (
            f"am broadcast -a com.selfpatch.app.HOT_PUSH_APPLIED "
            f"--es sha '{short}' --es files '{csv}' --ei gen {int(gen)} "
            f"-p com.selfpatch.app >/dev/null 2>&1"
        )
        rish(cmd, timeout=8)
    threading.Thread(target=fire, daemon=True).start()

def clear_hot_overrides(sha=""):
    with hot_lock:
        hot_state["files"] = {}
        hot_state["gen"] = int(hot_state.get("gen", 0)) + 1
        hot_state["sha"] = sha
        gen = hot_state["gen"]
        save_hot_manifest_locked()
    return gen

def mirror_status(snap):
    global last_mirror_key
    key = f"{snap['sha']}|{snap['state']}|{snap['pct']}|{snap['step']}"
    if key == last_mirror_key and snap["state"] not in ("failed", "done", "reverted"):
        return
    last_mirror_key = key
    payload = (json.dumps(snap) + "\n").encode("utf-8")
    def _send():
        rish(f"cat > {STATUS_FILE}.tmp && mv {STATUS_FILE}.tmp {STATUS_FILE} && chmod 644 {STATUS_FILE}", input_bytes=payload, timeout=8)
    threading.Thread(target=_send, daemon=True).start()

def set_status(sha=None, state=None, pct=None, step=None, error=None, mode=None, mirror=True):
    now = int(time.time())
    with state_lock:
        prev_state = build_state["state"]
        if sha is not None:
            build_state["sha"] = sha
        if mode is not None:
            build_state["mode"] = mode
        if state is not None:
            build_state["state"] = state
            if state in ("pulling", "assets", "building", "installing", "reverting") and prev_state not in ("pulling", "assets", "building", "installing", "reverting"):
                build_state["startedTs"] = now
            elif state in ("idle", "done", "failed", "reverted"):
                build_state["startedTs"] = 0
        if pct is not None:
            build_state["pct"] = int(pct)
        if step is not None:
            build_state["step"] = step
        if error is not None:
            build_state["error"] = error
        build_state["ts"] = now
        snap = dict(build_state)
    if mirror:
        mirror_status(snap)
    return snap

def get_status():
    with state_lock:
        snap = dict(build_state)
    st_ts = snap.get("startedTs", 0)
    snap["elapsedSec"] = max(0, int(time.time()) - st_ts) if st_ts else 0
    return snap

def check_crash_revert_flag():
    rc, out, _ = rish(f"[ -f {REVERT_FLAG} ] && echo YES || echo NO", timeout=4)
    if rc == 0 and "YES" in out:
        rish(f"rm -f {REVERT_FLAG}", timeout=4)
        _, raw_st, _ = rish(f"cat {STATUS_FILE} 2>/dev/null", timeout=4)
        git(["reset", "-q", "--hard", "origin/main"])
        git(["clean", "-q", "-fd", "-e", "local.properties", "-e", "app/libs/sherpa-onnx-2.0.3.aar", "-e", "app/src/main/assets/tier0_kws"])
        clear_hot_overrides(git_out(["rev-parse", "HEAD"]))
        try:
            obj = json.loads(raw_st.strip())
            set_status(sha=obj.get("sha", ""), state="reverted", pct=100, step=obj.get("step", "Auto-reverted"), error=obj.get("error", ""), mode="build", mirror=False)
        except Exception:
            set_status(sha=git_out(["rev-parse", "HEAD"]), state="reverted", pct=100, step="Auto-reverted after crash", error="Restored last good APK after crash.", mode="build", mirror=False)

def save_lkg(apk_path, sha):
    if not os.path.isfile(apk_path) or not sha:
        return False
    try:
        shutil.copyfile(apk_path, LKG_LOCAL)
        with open(LKG_SHA_FILE, "w", encoding="utf-8") as f:
            f.write(sha + "\n")
        rish(f"cat > {LKG_REMOTE}.tmp && mv {LKG_REMOTE}.tmp {LKG_REMOTE} && chmod 644 {LKG_REMOTE}", input_file=apk_path, timeout=45)
        return True
    except Exception:
        return False

def install_apk_and_launch(apk_path, sha, is_revert=False):
    remote = "/data/local/tmp/selfpatch-phone.apk"
    set_status(sha=sha, state="installing", pct=93, step="Streaming APK to Shizuku...", mode="build")
    rc, _, err = rish(f"cat > {remote}", input_file=apk_path, timeout=45)
    if rc != 0:
        return False, f"Failed streaming APK via Shizuku: {err}"
    set_status(sha=sha, state="installing", pct=96, step="pm install -r -g...", mode="build")
    rc, out, err = rish(f"pm install -r -g {remote} || pm install -r -d -g {remote}", timeout=90)
    combined = (out + "\n" + err).strip()
    if "Success" not in combined:
        rish(f"rm -f {remote}", timeout=5)
        return False, f"pm install failed: {combined}"

    rearm = (
        "S=com.selfpatch.app/com.selfpatch.app.MyAccessibilityService; "
        "cur=$(settings get secure enabled_accessibility_services 2>/dev/null); "
        "case \":$cur:\" in *\":$S:\"*) ;; *) "
        "if [ -z \"$cur\" ] || [ \"$cur\" = null ]; then new=$S; else new=\"$cur:$S\"; fi; "
        "settings put secure enabled_accessibility_services \"$new\"; "
        "settings put secure accessibility_enabled 1 ;; esac; "
        f"rm -f {remote}; "
        "am start -n com.selfpatch.app/com.selfpatch.app.MainActivity >/dev/null 2>&1"
    )
    rish(rearm, timeout=15)

    lkg_sha = read_text(LKG_SHA_FILE)
    if not is_revert and lkg_sha and sha and sha != lkg_sha:
        cw = f"""#!/system/bin/sh
sleep 7
if ! pidof com.selfpatch.app >/dev/null 2>&1; then
  sleep 2
  if ! pidof com.selfpatch.app >/dev/null 2>&1; then
    if [ -f {LKG_REMOTE} ]; then
      pm install -r -d -g {LKG_REMOTE} >/dev/null 2>&1 || true
      S=com.selfpatch.app/com.selfpatch.app.MyAccessibilityService
      cur=$(settings get secure enabled_accessibility_services 2>/dev/null)
      case ":$cur:" in
        *":$S:"*) ;;
        *)
          if [ -z "$cur" ] || [ "$cur" = null ]; then new=$S; else new="$cur:$S"; fi
          settings put secure enabled_accessibility_services "$new"
          settings put secure accessibility_enabled 1
          ;;
      esac
      TS=$(date +%s 2>/dev/null || echo 0)
      printf '{{"sha":"{lkg_sha}","state":"reverted","pct":100,"step":"Auto-reverted after crash","error":"Local build {sha[:7]} exited on launch; restored last good {lkg_sha[:7]}.","ts":%s}}\\n' "$TS" > {STATUS_FILE}
      chmod 644 {STATUS_FILE} 2>/dev/null || true
      touch {REVERT_FLAG}
      chmod 644 {REVERT_FLAG} 2>/dev/null || true
      am start -n com.selfpatch.app/com.selfpatch.app.MainActivity >/dev/null 2>&1 || true
    fi
  fi
fi
rm -f /data/local/tmp/selfpatch-crashwatch.sh
"""
        rish("cat > /data/local/tmp/selfpatch-crashwatch.sh && chmod 755 /data/local/tmp/selfpatch-crashwatch.sh", input_bytes=cw.encode("utf-8"), timeout=8)
        rish("if command -v nohup >/dev/null 2>&1; then nohup sh /data/local/tmp/selfpatch-crashwatch.sh </dev/null >/dev/null 2>&1 & else sh /data/local/tmp/selfpatch-crashwatch.sh </dev/null >/dev/null 2>&1 & fi", timeout=5)
    return True, "ok"

def run_build_locked(sha, save_as_lkg=False, is_revert=False):
    global active_proc, last_built_sha
    t0 = time.time()
    short = sha[:7] if sha else "local"
    set_status(sha=sha, state="assets", pct=74, step="Checking Tier 0 KWS assets...", error="", mode="build")
    ar = subprocess.run(["bash", ME, "assets"], capture_output=True, text=True, timeout=300)
    if cancel_requested:
        set_status(sha=sha, state="idle", pct=0, step="Build cancelled", error="", mode="build")
        return
    if ar.returncode != 0:
        err = (ar.stderr or ar.stdout or "prepare_assets failed")[-1200:]
        set_status(sha=sha, state="failed", pct=100, step="KWS asset prep failed", error=err, mode="build")
        return

    set_status(sha=sha, state="building", pct=76, step="Gradle configure...", mode="build")
    ver_code = str(int(time.time()) // 60)
    cmd = [
        GRADLE, "assembleRelease",
        "-x", "lintVitalAnalyzeRelease",
        "-x", "lintVitalReportRelease",
        "-x", "lintVitalRelease",
        f"-PverCode={ver_code}",
        f"-PverName=1.0.local-{short}",
        f"-PbuildCommitSha={sha}",
    ]
    log_path = os.path.join(os.environ.get("TMPDIR", "/tmp"), "gradle-build.log")
    lines = []
    milestones = [
        (":app:processReleaseResources", 77, "processReleaseResources"),
        (":app:compileReleaseKotlin", 79, "compileReleaseKotlin"),
        (":app:dexBuilderRelease", 82, "dexBuilderRelease"),
        (":app:mergeDexRelease", 85, "mergeDexRelease"),
        (":app:packageRelease", 88, "packageRelease"),
    ]
    seen_ms = set()
    try:
        proc = subprocess.Popen(cmd, cwd=SRC, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace")
        active_proc = proc
        with open(log_path, "w", encoding="utf-8") as lf:
            for line in proc.stdout:
                lf.write(line)
                lines.append(line.rstrip("\r\n"))
                for tok, pct, label in milestones:
                    if tok in line and tok not in seen_ms:
                        seen_ms.add(tok)
                        set_status(sha=sha, state="building", pct=pct, step=label, mode="build")
        rc = proc.wait()
    finally:
        active_proc = None

    if cancel_requested:
        set_status(sha=sha, state="idle", pct=0, step="Build cancelled", error="", mode="build")
        return

    if rc != 0:
        err_rx = re.compile(r"^(?:e:|FAILURE:|error:|> Compilation error|What went wrong)|Unresolved reference|Type mismatch|Redeclaration|Expecting")
        errs = [l for l in lines if err_rx.search(l)][:20]
        if not errs:
            errs = lines[-20:]
        set_status(sha=sha, state="failed", pct=100, step=f"Gradle failed ({short})", error="\n".join(errs), mode="build")
        return

    apk_path = os.path.join(SRC, APK_REL)
    last_built_sha = sha
    remote_sha = git_out(["rev-parse", "origin/main"])
    if save_as_lkg or (sha and remote_sha and sha == remote_sha):
        save_lkg(apk_path, sha)

    # New APK now contains all committed assets; clear stale hot overrides cleanly
    clear_hot_overrides(sha)

    ok, msg = install_apk_and_launch(apk_path, sha, is_revert=is_revert)
    if not ok:
        set_status(sha=sha, state="failed", pct=100, step="Install failed", error=msg, mode="build")
        return
    elapsed = int(time.time() - t0)
    verb = "Reverted" if is_revert else "Installed"
    set_status(sha=sha, state="done", pct=100, step=f"{verb} {short} in {elapsed}s", error="", mode="build")

def start_build_async(sha):
    def worker():
        global cancel_requested
        if not build_lock.acquire(blocking=False):
            return
        try:
            cancel_requested = False
            run_build_locked(sha)
        finally:
            build_lock.release()
    threading.Thread(target=worker, daemon=True).start()

def schedule_self_reload():
    def worker():
        time.sleep(0.8)
        subprocess.Popen(
            ["sh", "-c", f"sleep 1; nohup bash '{ME}' daemon </dev/null >>'{HOME}/.daemon.log' 2>&1 &"],
            start_new_session=True,
        )
        os._exit(0)
    threading.Thread(target=worker, daemon=True).start()

def handle_pull(requests):
    total_budget = 30000
    used = 0
    chunks = []
    for idx, raw_req in enumerate(requests):
        req = str(raw_req or "").strip()
        if not req:
            continue
        rem_items = max(1, len(requests) - idx)
        rem_budget = max(0, total_budget - used)
        if rem_budget < 220:
            chunks.append(f"\n## {req}\n[TRUNCATED: 30000-char pull budget reached; request separately]\n")
            continue
        item_budget = max(2500, rem_budget // rem_items) if rem_items > 1 else rem_budget
        item_budget = min(item_budget, rem_budget)
        out = [f"\n## {req}"]
        if req.startswith("grep:"):
            term = req[5:].strip()
            r = git(["grep", "-n", "-i", "-F", term], timeout=10)
            hits = [l[:160] for l in r.stdout.splitlines()[:40]] if r.returncode == 0 else []
            if not hits:
                out.append("(no matches)")
            else:
                out.extend(hits)
                if len(r.stdout.splitlines()) > 40:
                    out.append("[capped at 40 matches]")
        else:
            rm = re.search(r":(\d+)-(\d+)$", req)
            sym = ""
            if rm:
                path = req[:rm.start()]
                s_line, e_line = int(rm.group(1)), int(rm.group(2))
            else:
                if "#" in req:
                    path, sym = req.split("#", 1)
                else:
                    path = req
                s_line, e_line = 1, 999999
            path = path.strip().replace("\\", "/").lstrip("/")
            full = os.path.normpath(os.path.join(SRC, path))
            if ".." in path.split("/") or not full.startswith(os.path.normpath(SRC)) or not os.path.isfile(full):
                out.append("(file not found)")
            else:
                with open(full, "r", encoding="utf-8", errors="replace") as f:
                    flines = f.read().splitlines()
                if not flines:
                    out.append("(empty file)")
                else:
                    if sym:
                        decl_rx = re.compile(
                            r"^\s*(?:public |private |protected |internal |open |override |suspend |inline |data |sealed |enum |abstract |export |async )*"
                            r"(?:fun|class|object|interface|val|var|function|const|let|def)\s+" + re.escape(sym) + r"\b"
                        )
                        at = next((i for i, l in enumerate(flines) if decl_rx.search(l)), -1)
                        if at < 0:
                            at = next((i for i, l in enumerate(flines) if sym in l), -1)
                        if at < 0:
                            out.append(f"(symbol not found: {sym})")
                            block = "\n".join(out) + "\n"
                            chunks.append(block)
                            used += len(block)
                            continue
                        s_line = at + 1
                        e_line = min(len(flines), at + 100)
                    s_line = max(1, min(s_line, len(flines)))
                    e_line = max(s_line, min(e_line, len(flines)))
                    out.append(f"(lines {s_line} to {e_line} of {len(flines)})")
                    body = "\n".join(flines[s_line - 1:e_line])
                    max_body = max(200, item_budget - len("\n".join(out)) - 120)
                    if len(body) > max_body:
                        cut = body[:max_body]
                        shown = cut.count("\n") + 1
                        out.append(cut)
                        out.append(f"[TRUNCATED {path} after line {s_line + shown - 1}; request {path}:{s_line + shown}-{e_line}]")
                    else:
                        out.append(body)
        block = "\n".join(out) + "\n"
        chunks.append(block)
        used += len(block)
    return "".join(chunks)

def handle_apply(patch_text, auto_build=True, message=None, force_build=False):
    t0 = time.time()
    st = get_status()["state"]
    if st in ("pulling", "assets", "building", "installing", "reverting") or build_lock.locked():
        return {"ok": False, "stage": "CHECK", "error": "A build or revert is already in progress."}
    raw = str(patch_text or "").replace("\r\n", "\n")
    chunks = re.split(r"(?m)^===BLOCK===[ \t]*$", raw)
    staged = {}
    file_rx = re.compile(r"^\s*={3,}\s*FILE:\s*(.+?)\s*={2,}\s*$")
    for ch in chunks:
        cleaned = ch.replace("===END_PATCH===", "").strip("\n")
        if not cleaned.strip():
            continue
        lines = cleaned.split("\n")
        h_idx = next((i for i, l in enumerate(lines) if file_rx.match(l)), -1)
        if h_idx < 0:
            return {"ok": False, "stage": "CHECK", "error": "A patch block is missing its FILE header. Nothing changed."}
        path = file_rx.match(lines[h_idx]).group(1).strip().replace("\\", "/")
        if not path or path.startswith("/") or ".." in path.split("/"):
            return {"ok": False, "stage": "CHECK", "error": f"Invalid file path: {path}. Nothing changed."}
        body = lines[h_idx + 1:]
        if "".join(body).strip() == "===DELETE===":
            staged[path] = None
            continue
        s_idx = next((i for i, l in enumerate(body) if l.strip() == "===SPLIT==="), -1)
        if s_idx < 0:
            return {"ok": False, "stage": "CHECK", "error": f"{path}: missing ===SPLIT=== marker. Nothing changed."}
        old = "\n".join(body[:s_idx])
        new = "\n".join(body[s_idx + 1:])
        full = os.path.join(SRC, path)
        if path in staged:
            cur = staged[path]
            if cur is None:
                return {"ok": False, "stage": "CHECK", "error": f"{path}: already marked deleted. Nothing changed."}
        elif os.path.isfile(full):
            with open(full, "r", encoding="utf-8", errors="replace") as f:
                cur = f.read().replace("\r\n", "\n")
        else:
            if old.strip() == "":
                staged[path] = new
                continue
            return {"ok": False, "stage": "CHECK", "error": f"{path}: file not found. Nothing changed."}
        if not old.strip():
            return {"ok": False, "stage": "CHECK", "error": f"{path}: old lines are empty. Nothing changed."}
        cnt = cur.count(old)
        if cnt != 1:
            return {"ok": False, "stage": "CHECK", "error": f"{path}: old lines matched {cnt} times (must match exactly once). Nothing changed."}
        staged[path] = cur.replace(old, new, 1)

    if not staged:
        return {"ok": False, "stage": "CHECK", "error": "No valid patch edits found."}

    for path, content in staged.items():
        full = os.path.join(SRC, path)
        if content is None:
            if os.path.exists(full):
                os.remove(full)
        else:
            os.makedirs(os.path.dirname(full), exist_ok=True)
            with open(full, "w", encoding="utf-8", newline="\n") as f:
                f.write(content)

    git(["config", "user.name", "888znq"])
    git(["config", "user.email", "888znq@users.noreply.github.com"])
    git(["add", "-A"])
    if git(["diff", "--cached", "--quiet"]).returncode == 0:
        return {"ok": False, "stage": "CHECK", "error": "Patch produced no changes."}
    changed = list(staged.keys())
    is_hot = (not force_build) and (not needs_apk_build(changed))
    msg = message or f"{'hot' if is_hot else 'local'}: {', '.join(changed[:4])}"
    cr = git(["commit", "-m", msg])
    if cr.returncode != 0:
        return {"ok": False, "stage": "CHECK", "error": f"git commit failed: {(cr.stderr or cr.stdout)[:300]}"}
    sha = git_out(["rev-parse", "HEAD"])
    unpushed = int(git_out(["rev-list", "--count", "origin/main..HEAD"], "0") or "0")

    if is_hot:
        asset_files = []
        with hot_lock:
            for p in changed:
                norm = p.replace("\\", "/").lstrip("/")
                if norm.startswith(ASSETS_PREFIX):
                    rel = norm[len(ASSETS_PREFIX):]
                    full = os.path.join(SRC, norm)
                    if os.path.isfile(full):
                        hot_state["files"][rel] = file_sha256(full)
                    else:
                        hot_state["files"].pop(rel, None)
                    asset_files.append(rel)
            hot_state["gen"] = int(hot_state.get("gen", 0)) + 1
            hot_state["sha"] = sha
            hot_gen = hot_state["gen"]
            save_hot_manifest_locked()

        if "scripts/phone-build.sh" in changed:
            pb_src = os.path.join(SRC, "scripts", "phone-build.sh")
            if os.path.isfile(pb_src):
                chk = subprocess.run(["bash", "-n", pb_src], capture_output=True)
                if chk.returncode == 0:
                    shutil.copyfile(pb_src, ME)
                    os.chmod(ME, 0o755)
                    schedule_self_reload()

        if asset_files:
            broadcast_hot_push(sha, asset_files, hot_gen)

        ms = int((time.time() - t0) * 1000)
        set_status(sha=sha, state="done", pct=100, step=f"HOT PUSH {sha[:7]} ({len(changed)} file) in {ms}ms", error="", mode="hot", mirror=False)
        return {
            "ok": True,
            "mode": "hot",
            "hot": True,
            "hotGen": hot_gen,
            "sha": sha,
            "shortSha": sha[:7],
            "changed": changed,
            "assetFiles": asset_files,
            "unpushedCount": unpushed,
            "elapsedMs": ms,
        }

    if auto_build:
        set_status(sha=sha, state="assets", pct=72, step=f"Committed {sha[:7]} - starting build...", error="", mode="build")
        start_build_async(sha)
    return {"ok": True, "mode": "build", "hot": False, "sha": sha, "shortSha": sha[:7], "changed": changed, "unpushedCount": unpushed}

def start_push_async(token):
    def worker():
        head = git_out(["rev-parse", "HEAD"])
        with push_lock:
            push_state.update({"state": "pushing", "sha": head, "error": "", "ts": int(time.time())})
        askpass = None
        try:
            git(["remote", "set-url", "origin", REPO_URL])
            fd, askpass = tempfile.mkstemp(prefix="sp_ask_", suffix=".sh", dir=os.environ.get("TMPDIR", "/tmp"))
            with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as f:
                f.write("#!/data/data/com.termux/files/usr/bin/sh\ncase \"$1\" in *Username*) echo x-access-token;; *) printf '%s\\n' \"$SP_GH_TOK\";; esac\n")
            os.chmod(askpass, 0o700)
            env = dict(os.environ)
            env["GIT_TERMINAL_PROMPT"] = "0"
            env["GIT_ASKPASS"] = askpass
            env["SP_GH_TOK"] = token
            r = git(["push", "origin", "HEAD:main"], timeout=90, env=env)
            if r.returncode == 0:
                apk_path = os.path.join(SRC, APK_REL)
                if os.path.isfile(apk_path):
                    save_lkg(apk_path, head)
                with push_lock:
                    push_state.update({"state": "done", "sha": head, "error": "", "ts": int(time.time())})
            else:
                raw_err = (r.stderr or r.stdout or "push failed").replace(token, "<TOKEN>")
                tail = "\n".join([l for l in raw_err.splitlines() if l.strip()][-3:])
                with push_lock:
                    push_state.update({"state": "failed", "sha": head, "error": tail[:300], "ts": int(time.time())})
        except Exception as e:
            with push_lock:
                push_state.update({"state": "failed", "sha": head, "error": str(e).replace(token, "<TOKEN>")[:300], "ts": int(time.time())})
        finally:
            if askpass and os.path.exists(askpass):
                try:
                    os.remove(askpass)
                except Exception:
                    pass
    threading.Thread(target=worker, daemon=True).start()

def handle_revert():
    global cancel_requested
    diff_files = [l.strip() for l in git_out(["diff", "--name-only", "origin/main..HEAD"]).splitlines() if l.strip()]
    if diff_files and (not needs_apk_build(diff_files)) and (not build_lock.locked()):
        git(["reset", "-q", "--hard", "origin/main"])
        git(["clean", "-q", "-fd", "-e", "local.properties", "-e", "app/libs/sherpa-onnx-2.0.3.aar", "-e", "app/src/main/assets/tier0_kws"])
        target = git_out(["rev-parse", "HEAD"])
        gen = clear_hot_overrides(target)
        broadcast_hot_push(target, ["hot_theme.json"], gen)
        set_status(sha=target, state="done", pct=100, step=f"Hot-reverted to {target[:7]}", error="", mode="hot", mirror=False)
        return {"ok": True, "mode": "hot", "sha": target}

    cancel_requested = True
    proc = active_proc
    if proc is not None:
        try:
            proc.terminate()
        except Exception:
            pass
    def worker():
        global cancel_requested
        with build_lock:
            cancel_requested = False
            set_status(state="reverting", pct=40, step="Resetting to origin/main...", error="", mode="build")
            git(["fetch", "-q", "origin", "main"], timeout=30)
            git(["reset", "-q", "--hard", "origin/main"])
            git(["clean", "-q", "-fd", "-e", "local.properties", "-e", "app/libs/sherpa-onnx-2.0.3.aar", "-e", "app/src/main/assets/tier0_kws"])
            target = git_out(["rev-parse", "HEAD"])
            clear_hot_overrides(target)
            lkg_sha = read_text(LKG_SHA_FILE)
            if os.path.isfile(LKG_LOCAL) and lkg_sha and lkg_sha == target:
                ok, msg = install_apk_and_launch(LKG_LOCAL, target, is_revert=True)
                if ok:
                    set_status(sha=target, state="done", pct=100, step=f"Reverted to {target[:7]}", error="", mode="build")
                else:
                    set_status(sha=target, state="failed", pct=100, step="Revert install failed", error=msg, mode="build")
            else:
                run_build_locked(target, save_as_lkg=True, is_revert=True)
    threading.Thread(target=worker, daemon=True).start()
    return {"ok": True, "mode": "build"}

class Handler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass

    def send_json(self, obj, code=200):
        data = json.dumps(obj).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(data)

    def read_json(self):
        try:
            n = int(self.headers.get("Content-Length", "0"))
            raw = self.rfile.read(n) if n > 0 else b"{}"
            return json.loads(raw.decode("utf-8", "replace"))
        except Exception:
            return {}

    def do_GET(self):
        parsed = urlparse(self.path)
        p = parsed.path
        if p == "/health":
            head = git_out(["rev-parse", "HEAD"])
            remote = git_out(["rev-parse", "origin/main"])
            unpushed = int(git_out(["rev-list", "--count", "origin/main..HEAD"], "0") or "0")
            lkg_sha = read_text(LKG_SHA_FILE)
            st = get_status()
            with hot_lock:
                h_gen = hot_state["gen"]
                h_cnt = len(hot_state["files"])
            self.send_json({
                "ok": True,
                "ready": True,
                "hotPushReady": True,
                "hotGen": h_gen,
                "hotFileCount": h_cnt,
                "building": st["state"] in ("pulling", "assets", "building", "installing", "reverting"),
                "headSha": head,
                "shortSha": head[:7],
                "remoteSha": remote,
                "remoteShort": remote[:7],
                "unpushedCount": unpushed,
                "lastGoodSha": lkg_sha,
                "hasLastGoodApk": os.path.isfile(LKG_LOCAL),
                "shizukuReady": shizuku_ready_cached(),
                "uptimeSec": int(time.time() - START_TS),
                "lastStatus": st,
            })
        elif p == "/hot-manifest":
            with hot_lock:
                snap = {"ok": True, "gen": hot_state["gen"], "sha": hot_state["sha"], "files": dict(hot_state["files"])}
            self.send_json(snap)
        elif p == "/hot-file":
            qs = parse_qs(parsed.query)
            rel = (qs.get("path") or [""])[0].replace("\\", "/").lstrip("/")
            if not rel or ".." in rel.split("/"):
                self.send_json({"ok": False, "error": "invalid path"}, 400)
                return
            assets_root = os.path.normpath(os.path.join(SRC, "app", "src", "main", "assets"))
            full = os.path.normpath(os.path.join(assets_root, rel))
            if not full.startswith(assets_root) or not os.path.isfile(full):
                self.send_json({"ok": False, "error": "not found"}, 404)
                return
            with open(full, "rb") as f:
                data = f.read()
            self.send_response(200)
            self.send_header("Content-Type", "application/octet-stream")
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(data)
        elif p == "/map":
            head = git_out(["rev-parse", "HEAD"])
            r = git(["ls-files"], timeout=15)
            files = [f for f in r.stdout.splitlines() if f.endswith(CODE_EXT)] if r.returncode == 0 else []
            self.send_json({"ok": True, "headSha": head, "files": files})
        elif p == "/status":
            self.send_json(get_status())
        elif p == "/push-status":
            with push_lock:
                self.send_json(dict(push_state))
        else:
            self.send_json({"ok": False, "error": "not found"}, 404)

    def do_POST(self):
        parsed = urlparse(self.path)
        p = parsed.path
        if p == "/pull":
            body = self.read_json()
            reqs = body.get("requests") or []
            self.send_json({"ok": True, "text": handle_pull(reqs)})
        elif p == "/apply":
            body = self.read_json()
            res = handle_apply(
                body.get("patchText", ""),
                bool(body.get("autoBuild", True)),
                body.get("message"),
                bool(body.get("forceBuild", False)),
            )
            self.send_json(res)
        elif p == "/build":
            if build_lock.locked():
                self.send_json({"ok": False, "error": "already building"}, 409)
                return
            sha = git_out(["rev-parse", "HEAD"])
            set_status(sha=sha, state="assets", pct=72, step=f"Queued {sha[:7]}...", error="", mode="build")
            start_build_async(sha)
            self.send_json({"ok": True, "sha": sha, "shortSha": sha[:7]})
        elif p == "/push":
            tok = (self.headers.get("X-GH-Token") or "").strip()
            if not tok:
                self.send_json({"ok": False, "error": "missing X-GH-Token header"}, 400)
                return
            with push_lock:
                if push_state["state"] == "pushing":
                    self.send_json({"ok": False, "error": "push already in progress"}, 409)
                    return
            start_push_async(tok)
            self.send_json({"ok": True})
        elif p == "/revert":
            self.send_json(handle_revert())
        else:
            self.send_json({"ok": False, "error": "not found"}, 404)

class ReuseServer(ThreadingHTTPServer):
    allow_reuse_address = True

git(["fetch", "-q", "origin", "main"], timeout=20)
shizuku_ready()
check_crash_revert_flag()
if not os.path.isfile(LKG_LOCAL):
    h0 = git_out(["rev-parse", "HEAD"])
    r0 = git_out(["rev-parse", "origin/main"])
    apk0 = os.path.join(SRC, APK_REL)
    if h0 and h0 == r0 and os.path.isfile(apk0):
        save_lkg(apk0, h0)

print(f"SelfPatch HotPush daemon listening on 127.0.0.1:{PORT}", flush=True)
ReuseServer(("127.0.0.1", PORT), Handler).serve_forever()
PY_DAEMON
}

case "${1:-daemon}" in
  daemon) daemon ;;
  setup)  setup; daemon ;;
  assets) prepare_assets ;;
  once)   once ;;
  watch)  watch_loop ;;
  *)      echo "Use: daemon | setup | assets | once | watch"; exit 1 ;;
esac