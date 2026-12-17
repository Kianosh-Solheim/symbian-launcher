#!/usr/bin/env python3
"""
Pi Voicemail — answers missed calls (via Asterisk), transcribes them in Norwegian with
Whisper, and serves a small web inbox + JSON API.

Roles (one file, three entry points):
  voicemail.py hook <id> <number> <name-base64> <epoch>   called by Asterisk when a call ends
  voicemail.py worker                                       transcribes new recordings
  voicemail.py web                                          inbox at http://<pi>:8090
"""
import base64, glob, hmac, html, json, os, re, shutil, subprocess, sys, threading, time, wave
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

CONFIG_PATH = os.environ.get("VOICEMAIL_CONFIG", "/etc/voicemail/config.json")
DEFAULTS = {
    "data_dir": "/var/lib/voicemail",
    "web_port": 8090,
    "web_user": "admin",
    "web_password": "",
    "api_token": "",
    "model": "auto",            # auto | tiny | base | small | medium | large-v3 | path to a CTranslate2 model
    "language": "no",
    "ntfy_topic": "",            # optional: push a notification via ntfy.sh
    "min_seconds": 2,            # recordings shorter than this are dropped (hang-ups)
}


def load_config():
    cfg = dict(DEFAULTS)
    try:
        with open(CONFIG_PATH) as f:
            cfg.update(json.load(f))
    except FileNotFoundError:
        pass
    return cfg


CFG = load_config()
DATA = CFG["data_dir"]
INCOMING = os.path.join(DATA, "incoming")
MESSAGES = os.path.join(DATA, "messages")
GREETING = os.path.join(DATA, "greeting")
ID_RE = re.compile(r"^[0-9A-Za-z._+-]{1,80}$")


def ensure_dirs():
    for d in (INCOMING, MESSAGES, GREETING):
        os.makedirs(d, exist_ok=True)


def wav_seconds(path):
    try:
        with wave.open(path) as w:
            return round(w.getnframes() / float(w.getframerate()), 1)
    except Exception:
        return 0.0


def write_json(path, obj):
    tmp = path + ".tmp"
    with open(tmp, "w") as f:
        json.dump(obj, f, ensure_ascii=False, indent=1)
    os.replace(tmp, path)


# ───────────────────────────── hook (from Asterisk) ─────────────────────────────

def cmd_hook(args):
    ensure_dirs()
    if len(args) < 4 or not ID_RE.match(args[0]):
        return
    msg_id, number, name_b64, epoch = args[0], args[1], args[2], args[3]
    wav = os.path.join(INCOMING, msg_id + ".wav")
    if not os.path.exists(wav):
        return  # caller hung up during the greeting
    secs = wav_seconds(wav)
    if secs < float(CFG["min_seconds"]):
        os.remove(wav)
        return
    try:
        name = base64.b64decode(name_b64).decode("utf-8", "replace").strip()
    except Exception:
        name = ""
    write_json(os.path.join(INCOMING, msg_id + ".json"), {
        "id": msg_id,
        "number": number,
        "name": name,
        "time": int(float(epoch or time.time())),
        "duration": secs,
        "transcript": None,
        "heard": False,
    })


# ───────────────────────────── worker (transcription) ─────────────────────────────

_model = None


def pick_model_name():
    m = CFG["model"]
    if m != "auto":
        return m
    try:
        board = open("/proc/device-tree/model").read()
    except Exception:
        board = ""
    return "medium" if "Raspberry Pi 5" in board else "small"


def get_model():
    global _model
    if _model is None:
        from faster_whisper import WhisperModel
        _model = WhisperModel(pick_model_name(), device="cpu", compute_type="int8", cpu_threads=os.cpu_count() or 4)
    return _model


def transcribe(path):
    try:
        segments, _info = get_model().transcribe(path, language=CFG["language"] or None, beam_size=5, vad_filter=True)
        text = " ".join(s.text.strip() for s in segments).strip()
        return text or "(no speech)"
    except ImportError:
        return "(transcription not installed)"
    except Exception as e:
        return f"(transcription failed: {e})"


def notify(meta):
    topic = CFG.get("ntfy_topic")
    if not topic:
        return
    who = meta.get("name") or meta.get("number") or "Unknown"
    body = (meta.get("transcript") or "")[:300]
    try:
        req = urllib.request.Request(f"https://ntfy.sh/{topic}", data=body.encode(), method="POST",
                                     headers={"Title": f"Voicemail from {who}", "Tags": "telephone_receiver"})
        urllib.request.urlopen(req, timeout=10).read()
    except Exception:
        pass


def process_one(meta_path):
    meta = json.load(open(meta_path))
    msg_id = meta["id"]
    wav = os.path.join(INCOMING, msg_id + ".wav")
    if not os.path.exists(wav):
        os.remove(meta_path)
        return
    meta["transcript"] = transcribe(wav)
    shutil.move(wav, os.path.join(MESSAGES, msg_id + ".wav"))
    write_json(os.path.join(MESSAGES, msg_id + ".json"), meta)
    os.remove(meta_path)
    notify(meta)
    print(f"[worker] {msg_id}: {meta['transcript'][:80]}", flush=True)


def cmd_worker(_args):
    ensure_dirs()
    print(f"[worker] model={pick_model_name()} language={CFG['language']}", flush=True)
    # Load the model once up front so the first message is quick.
    try:
        get_model()
    except Exception as e:
        print(f"[worker] model not loaded yet: {e}", flush=True)
    while True:
        for meta_path in sorted(glob.glob(os.path.join(INCOMING, "*.json"))):
            try:
                process_one(meta_path)
            except Exception as e:
                print(f"[worker] error on {meta_path}: {e}", flush=True)
        time.sleep(2)


# ───────────────────────────── web inbox ─────────────────────────────

def list_messages():
    out = []
    for p in glob.glob(os.path.join(MESSAGES, "*.json")):
        try:
            out.append(json.load(open(p)))
        except Exception:
            pass
    pending = []
    for p in glob.glob(os.path.join(INCOMING, "*.json")):
        try:
            m = json.load(open(p)); m["transcript"] = None; m["pending"] = True; pending.append(m)
        except Exception:
            pass
    return sorted(out + pending, key=lambda m: m.get("time", 0), reverse=True)


def sip_status():
    try:
        r = subprocess.run(["asterisk", "-rx", "pjsip show contacts"], capture_output=True, text=True, timeout=5)
        if "ht813" in r.stdout and "Avail" in r.stdout:
            return "connected"
        return "waiting for the HT813 to connect" if r.returncode == 0 else "asterisk not reachable"
    except Exception:
        return "asterisk not reachable"


PAGE = r"""<!doctype html><html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Voicemail</title>
<style>
:root{--bg:#0f1115;--card:#181b22;--fg:#e8eaf0;--mut:#98a0b0;--acc:#4f8cff;--new:#ffb547;--bad:#ff6b6b}
@media (prefers-color-scheme:light){:root{--bg:#f4f5f8;--card:#fff;--fg:#14161c;--mut:#5c6475;--acc:#2563eb;--new:#c07a00;--bad:#c0392b}}
*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--fg);font:16px/1.45 system-ui,sans-serif}
main{max-width:760px;margin:0 auto;padding:16px}
h1{font-size:22px;margin:8px 0 4px}.sub{color:var(--mut);font-size:14px;margin-bottom:16px}
.card{background:var(--card);border-radius:12px;padding:14px 16px;margin:10px 0;box-shadow:0 1px 2px #0003}
.top{display:flex;gap:8px;align-items:baseline;flex-wrap:wrap}.who{font-weight:700}.when{color:var(--mut);font-size:14px;margin-left:auto}
.newdot{width:9px;height:9px;border-radius:50%;background:var(--new);display:inline-block}
.tx{margin:8px 0;white-space:pre-wrap}.pending{color:var(--mut);font-style:italic}
audio{width:100%;margin-top:4px}button,.btn{background:none;border:1px solid var(--mut);color:var(--fg);border-radius:8px;padding:6px 12px;font:inherit;cursor:pointer}
button.danger{border-color:var(--bad);color:var(--bad)}.row{display:flex;gap:8px;margin-top:8px;flex-wrap:wrap}
details{margin-top:24px}summary{cursor:pointer;color:var(--acc)}.empty{color:var(--mut);text-align:center;padding:40px 0}
</style></head><body><main>
<h1>Voicemail</h1><div class="sub" id="status">…</div>
<div id="list"></div>
<details><summary>Greeting</summary><div class="card">
<p>This plays before the beep. Record a new one or upload an audio file (any format).</p>
<audio controls src="/api/greeting" id="greet"></audio>
<div class="row"><button id="rec">● Record</button><label class="btn">Upload file<input type="file" accept="audio/*" id="file" hidden></label></div>
<p class="sub" id="gmsg"></p></div></details>
</main><script>
const $=s=>document.querySelector(s);
const fmtTime=t=>new Date(t*1000).toLocaleString('nb-NO',{dateStyle:'medium',timeStyle:'short'});
const esc=s=>(s||'').replace(/[&<>"]/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c]));
async function load(){
  const r=await fetch('/api/messages');const d=await r.json();
  $('#status').textContent=`${d.messages.length} message(s) · line: ${d.line} · model: ${d.model}`;
  if(!d.messages.length){$('#list').innerHTML='<div class="empty">No messages</div>';return}
  $('#list').innerHTML=d.messages.map(m=>`<div class="card"><div class="top">
   ${m.heard?'':'<span class="newdot"></span>'}<span class="who">${esc(m.name||m.number||'Unknown number')}</span>
   ${m.name&&m.number?`<span class="sub">${esc(m.number)}</span>`:''}<span class="when">${fmtTime(m.time)} · ${Math.round(m.duration)} s</span></div>
   <div class="tx ${m.pending?'pending':''}">${m.pending?'Transcribing…':esc(m.transcript)}</div>
   ${m.pending?'':`<audio controls preload="none" src="/audio/${m.id}" onplay="heard('${m.id}')"></audio>
   <div class="row">${m.number?`<a class="btn" href="tel:${esc(m.number)}">Call back</a>`:''}<button class="danger" onclick="del('${m.id}')">Delete</button></div>`}
  </div>`).join('');
}
async function heard(id){await fetch('/api/messages/'+id+'/heard',{method:'POST'})}
async function del(id){if(confirm('Delete this message?')){await fetch('/api/messages/'+id,{method:'DELETE'});load()}}
async function upload(blob){$('#gmsg').textContent='Saving…';const r=await fetch('/api/greeting',{method:'POST',body:blob});
  $('#gmsg').textContent=r.ok?'Saved.':'Could not save: '+await r.text();$('#greet').src='/api/greeting?'+Date.now()}
$('#file').onchange=e=>e.target.files[0]&&upload(e.target.files[0]);
let rec=null;$('#rec').onclick=async()=>{
  if(rec){rec.stop();return}
  if(!navigator.mediaDevices){$('#gmsg').textContent='Recording needs HTTPS (e.g. tailscale serve). Upload a file instead.';return}
  const s=await navigator.mediaDevices.getUserMedia({audio:true});const ch=[];rec=new MediaRecorder(s);
  rec.ondataavailable=e=>ch.push(e.data);rec.onstop=()=>{s.getTracks().forEach(t=>t.stop());rec=null;$('#rec').textContent='● Record';upload(new Blob(ch))};
  rec.start();$('#rec').textContent='■ Stop';$('#gmsg').textContent='Recording… press Stop when done.'};
load();setInterval(load,15000);
</script></body></html>"""


class Handler(BaseHTTPRequestHandler):
    server_version = "PiVoicemail"

    def log_message(self, fmt, *args):
        pass

    def authed(self):
        tok = CFG.get("api_token")
        if tok and hmac.compare_digest(self.headers.get("X-Token", ""), tok):
            return True
        pw = CFG.get("web_password")
        if not pw:
            return True
        h = self.headers.get("Authorization", "")
        if h.startswith("Basic "):
            try:
                u, _, p = base64.b64decode(h[6:]).decode().partition(":")
                return hmac.compare_digest(u, CFG["web_user"]) and hmac.compare_digest(p, pw)
            except Exception:
                return False
        return False

    def send(self, code, body=b"", ctype="text/plain; charset=utf-8", extra=None):
        if isinstance(body, str):
            body = body.encode()
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        for k, v in (extra or {}).items():
            self.send_header(k, v)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def guard(self):
        if self.authed():
            return True
        self.send(401, "Login required", extra={"WWW-Authenticate": 'Basic realm="Voicemail"'})
        return False

    def send_file(self, path, ctype):
        if not os.path.exists(path):
            return self.send(404, "Not found")
        with open(path, "rb") as f:
            self.send(200, f.read(), ctype)

    def do_GET(self):
        if not self.guard():
            return
        path = self.path.split("?")[0]
        if path == "/":
            return self.send(200, PAGE, "text/html; charset=utf-8")
        if path == "/api/messages":
            body = json.dumps({"messages": list_messages(), "line": sip_status(), "model": pick_model_name()}, ensure_ascii=False)
            return self.send(200, body, "application/json; charset=utf-8")
        if path == "/api/greeting":
            return self.send_file(os.path.join(GREETING, "greeting.wav"), "audio/wav")
        m = re.match(r"^/audio/([^/]+)$", path)
        if m and ID_RE.match(m.group(1)):
            return self.send_file(os.path.join(MESSAGES, m.group(1) + ".wav"), "audio/wav")
        self.send(404, "Not found")

    do_HEAD = do_GET

    def do_POST(self):
        if not self.guard():
            return
        path = self.path.split("?")[0]
        m = re.match(r"^/api/messages/([^/]+)/heard$", path)
        if m and ID_RE.match(m.group(1)):
            p = os.path.join(MESSAGES, m.group(1) + ".json")
            if os.path.exists(p):
                meta = json.load(open(p)); meta["heard"] = True; write_json(p, meta)
            return self.send(200, "ok")
        if path == "/api/greeting":
            n = int(self.headers.get("Content-Length", "0"))
            if n <= 0 or n > 20 * 1024 * 1024:
                return self.send(400, "Empty or too large")
            raw = os.path.join(GREETING, "upload.tmp")
            with open(raw, "wb") as f:
                f.write(self.rfile.read(n))
            out = os.path.join(GREETING, "greeting.new.wav")
            # Telephone format: 8 kHz mono 16-bit, a little normalised.
            r = subprocess.run(["ffmpeg", "-y", "-loglevel", "error", "-i", raw, "-af", "loudnorm=I=-18:TP=-2",
                                "-ar", "8000", "-ac", "1", "-c:a", "pcm_s16le", out], capture_output=True, text=True)
            os.remove(raw)
            if r.returncode != 0:
                return self.send(400, "Could not read that audio: " + r.stderr[-200:])
            os.replace(out, os.path.join(GREETING, "greeting.wav"))
            return self.send(200, "ok")
        self.send(404, "Not found")

    def do_DELETE(self):
        if not self.guard():
            return
        m = re.match(r"^/api/messages/([^/]+)$", self.path.split("?")[0])
        if m and ID_RE.match(m.group(1)):
            for ext in (".json", ".wav"):
                p = os.path.join(MESSAGES, m.group(1) + ext)
                if os.path.exists(p):
                    os.remove(p)
            return self.send(200, "ok")
        self.send(404, "Not found")


def cmd_web(_args):
    ensure_dirs()
    port = int(CFG["web_port"])
    srv = ThreadingHTTPServer(("0.0.0.0", port), Handler)
    print(f"[web] http://0.0.0.0:{port}", flush=True)
    srv.serve_forever()


if __name__ == "__main__":
    role = sys.argv[1] if len(sys.argv) > 1 else ""
    {"hook": cmd_hook, "worker": cmd_worker, "web": cmd_web}.get(role, lambda a: print(__doc__))(sys.argv[2:])
