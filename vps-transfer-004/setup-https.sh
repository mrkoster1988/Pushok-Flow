#!/bin/bash
set -Eeuo pipefail
umask 077
[[ $(id -u) = 0 && $(hostname -s) = vm183730 ]] || { echo "Wrong VPS"; exit 1; }
for host in control.pushok.shop api.pushok.shop; do
  ip=$(getent ahostsv4 "$host" | awk '{print $1}' | sort -u)
  [[ "$ip" = 48.102.12.59 ]] || { echo "Wrong DNS: $host -> $ip"; exit 1; }
done
systemctl is-active --quiet pushok-stage.service
systemctl is-active --quiet pushok-management.service
test -s /etc/pushok-management.token
if [[ -e /etc/caddy/Caddyfile || -e /etc/pushok-control.token || -e /opt/pushok-control || -e /etc/systemd/system/pushok-control.service ]]; then
  echo "Existing configuration found: refusing to overwrite"; exit 1
fi
if ss -H -ltn '( sport = :80 or sport = :443 )' | grep -q .; then echo "Ports 80/443 already in use"; exit 1; fi
export DEBIAN_FRONTEND=noninteractive
apt-get update
apt-get install -y --no-install-recommends caddy ca-certificates curl
install -d -m 755 /opt/pushok-control
python3 -c 'import secrets; print(secrets.token_hex(32))' > /etc/pushok-control.token
chmod 600 /etc/pushok-control.token
cat > /opt/pushok-control/web.py <<'PY'
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import hmac, hashlib, json, os, secrets, time, threading, html, urllib.parse, urllib.request
from http.cookies import SimpleCookie
from pathlib import Path
KEY=(Path(os.environ["CREDENTIALS_DIRECTORY"])/"token").read_text().strip()
API_KEY=(Path(os.environ["CREDENTIALS_DIRECTORY"])/"api_token").read_text().strip()
SESSION_KEY=secrets.token_bytes(32)
LOCK=threading.Lock()
ATTEMPTS=[]
QUEUE=Path("/run/pushok-control/request")
def mac(s): return hmac.new(SESSION_KEY,s.encode(),hashlib.sha256).hexdigest()
def status():
    try:
        req=urllib.request.Request("http://127.0.0.1:18788/v1/status",headers={"Authorization":"Bearer "+API_KEY})
        with urllib.request.urlopen(req,timeout=4) as r: v=json.load(r)
    except Exception: v={"app_healthy":False}
    try: v["last_job"]=json.loads(Path("/run/pushok-control-job.json").read_text())
    except Exception: v["last_job"]=None
    return v
class Handler(BaseHTTPRequestHandler):
    def session(self):
        try:
            c=SimpleCookie(self.headers.get("Cookie",""))["sid"].value
            t,n,s=c.split(".")
            if int(t)>time.time() and hmac.compare_digest(s,mac(t+"."+n)): return c
        except Exception: pass
        return None
    def page(self,body,code=200,cookie=None):
        b=("<!doctype html><html lang='ru'><meta charset='utf-8'><meta name='viewport' content='width=device-width, initial-scale=1'><title>Pushok VPS</title><style>body{font:16px system-ui;background:#f4f6f7;color:#172222;margin:0;padding:24px;max-width:640px;margin:auto}main{background:white;border-radius:16px;padding:24px}input,button{box-sizing:border-box;font:inherit;padding:12px;margin:6px 0;width:100%;border:1px solid #cbd5d3;border-radius:8px}button{background:#176a60;color:white;border:0}pre{white-space:pre-wrap;overflow-wrap:anywhere}</style><main><h1>Пушок — управление VPS</h1>"+body+"</main></html>").encode()
        self.send_response(code)
        self.send_header("Content-Type","text/html; charset=utf-8")
        self.send_header("Cache-Control","no-store")
        self.send_header("Content-Security-Policy","default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'")
        self.send_header("X-Content-Type-Options","nosniff")
        if cookie:self.send_header("Set-Cookie",cookie)
        self.send_header("Content-Length",str(len(b)));self.end_headers();self.wfile.write(b)
    def login(self,note="",code=200):
        self.page("<p>"+html.escape(note)+"</p><form method='post' action='/login'><label>Логин<input name='username' autocomplete='username' required></label><label>Ключ управления<input name='password' type='password' autocomplete='current-password' required></label><button type='submit'>Войти</button></form>",code)
    def do_GET(self):
        if self.path!="/":self.send_error(404);return
        s=self.session()
        if not s:self.login();return
        csrf=mac("csrf."+s)
        self.page("<p>Новый VPS vm183730 · 48.102.12.59</p><pre>"+html.escape(json.dumps(status(),ensure_ascii=False,indent=2))+"</pre><form method='post' action='/job'><input type='hidden' name='csrf' value='"+csrf+"'><button name='action' value='backup'>Создать резервную копию</button><button name='action' value='restart'>Перезапустить только Pushok</button></form><p><a href='/'>Обновить статус</a></p>")
    def do_POST(self):
        try:
            n=int(self.headers.get("Content-Length","0"))
            if not 0<n<=4096:self.send_error(400);return
            form=urllib.parse.parse_qs(self.rfile.read(n).decode(),keep_blank_values=True,max_num_fields=8)
        except Exception:self.send_error(400);return
        field=lambda k:form.get(k,[""])[0]
        if self.path=="/login":
            with LOCK:
                now=time.monotonic();ATTEMPTS[:]=[t for t in ATTEMPTS if now-t<300]
                if len(ATTEMPTS)>=8:self.login("Подождите 5 минут",429);return
                ATTEMPTS.append(now)
            if field("username")!="pushok" or not hmac.compare_digest(field("password").encode(),KEY.encode()):self.login("Неверные данные",401);return
            with LOCK:ATTEMPTS.clear()
            base=str(int(time.time()+28800))+"."+secrets.token_hex(16)
            self.send_response(303);self.send_header("Location","/");self.send_header("Cache-Control","no-store");self.send_header("Set-Cookie","sid="+base+"."+mac(base)+"; Secure; HttpOnly; SameSite=Strict; Path=/; Max-Age=28800");self.end_headers();return
        s=self.session()
        if self.path!="/job" or not s or not hmac.compare_digest(field("csrf").encode(),mac("csrf."+s).encode()):self.send_error(403);return
        action=field("action")
        if action not in ("backup","restart"):self.send_error(400);return
        with LOCK:
            if QUEUE.exists():self.send_error(409,"Task already queued");return
            p=QUEUE.with_name("request.tmp")
            p.write_text(action);os.replace(p,QUEUE)
        self.send_response(303);self.send_header("Location","/");self.end_headers()
    def log_message(self,fmt,*args): pass
ThreadingHTTPServer(("127.0.0.1",18789),Handler).serve_forever()
PY
cat > /opt/pushok-control/worker.py <<'PY'
import os, stat, json, subprocess, time
from pathlib import Path
p=Path("/run/pushok-control/request")
try:
    fd=os.open(p,os.O_RDONLY|os.O_NOFOLLOW|os.O_NONBLOCK)
    with os.fdopen(fd,"rb") as f:
        if not stat.S_ISREG(os.fstat(f.fileno()).st_mode):raise ValueError("not a file")
        action=f.read(32).decode()
except Exception: action=""
try:p.unlink()
except FileNotFoundError:pass
cmd={"backup":["/usr/bin/systemctl","start","pushok-backup.service"],"restart":["/usr/bin/systemctl","restart","pushok-stage.service"]}.get(action)
if cmd:
    try:r=subprocess.run(cmd,timeout=120,capture_output=True).returncode
    except Exception:r=1
    tmp=Path("/run/pushok-control-job.tmp")
    tmp.write_text(json.dumps({"action":action,"ok":r==0,"utc":time.strftime("%Y-%m-%dT%H:%M:%SZ",time.gmtime())}))
    tmp.chmod(0o644);os.replace(tmp,"/run/pushok-control-job.json")
PY
chmod 644 /opt/pushok-control/*.py
python3 -m py_compile /opt/pushok-control/*.py
cat > /etc/systemd/system/pushok-control.service <<'UNIT'
[Unit]
Description=Pushok restricted HTTPS control UI
After=pushok-management.service
[Service]
DynamicUser=yes
LoadCredential=token:/etc/pushok-control.token
LoadCredential=api_token:/etc/pushok-management.token
RuntimeDirectory=pushok-control
RuntimeDirectoryMode=0700
ExecStart=/usr/bin/python3 -B /opt/pushok-control/web.py
ProtectSystem=strict
ProtectHome=yes
PrivateTmp=yes
NoNewPrivileges=yes
MemoryMax=128M
TasksMax=48
Restart=on-failure
[Install]
WantedBy=multi-user.target
UNIT
cat > /etc/systemd/system/pushok-control-job.service <<'UNIT'
[Unit]
Description=Run allowlisted Pushok management action
[Service]
Type=oneshot
ExecStart=/usr/bin/python3 -B /opt/pushok-control/worker.py
UNIT
cat > /etc/systemd/system/pushok-control-job.path <<'UNIT'
[Unit]
Description=Watch Pushok management request
[Path]
PathExists=/run/pushok-control/request
Unit=pushok-control-job.service
[Install]
WantedBy=multi-user.target
UNIT
chmod 644 /etc/systemd/system/pushok-control.service /etc/systemd/system/pushok-control-job.service /etc/systemd/system/pushok-control-job.path
systemctl daemon-reload
systemctl enable --now pushok-control.service pushok-control-job.path
cat > /etc/caddy/Caddyfile <<'CADDY'
control.pushok.shop {
    reverse_proxy 127.0.0.1:18789
}
api.pushok.shop {
    @diagnostic {
        method GET
        path /v1/status
    }
    handle @diagnostic {
        reverse_proxy 127.0.0.1:18788
    }
    handle {
        respond 404
    }
}
CADDY
chmod 644 /etc/caddy/Caddyfile
caddy validate --config /etc/caddy/Caddyfile
if command -v ufw >/dev/null && LC_ALL=C ufw status | grep -q '^Status: active'; then
  ufw allow 80/tcp
  ufw allow 443/tcp
fi
systemctl enable caddy
systemctl restart caddy
systemctl is-active caddy pushok-control.service pushok-control-job.path
for i in {1..18}; do
    if curl -fsS --max-time 8 https://control.pushok.shop/ >/dev/null && [[ $(curl -sS --max-time 8 -o /dev/null -w '%{http_code}' https://api.pushok.shop/v1/status) = 401 ]]; then
        echo "HTTPS OK; unauthenticated API correctly returns 401"; exit 0
    fi
    sleep 5
done
echo "Services active; TLS check pending. Inspect: journalctl -u caddy -n 40 --no-pager"
exit 2
