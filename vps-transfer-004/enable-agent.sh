#!/bin/bash
set -Eeuo pipefail
umask 077
[[ $(id -u) = 0 && $(hostname -s) = vm183730 ]] || { echo "Wrong VPS"; exit 1; }
systemctl is-active --quiet pushok-control
systemctl is-active --quiet pushok-management
test -s /etc/pushok-management.token
test ! -e /opt/pushok-agent
test ! -e /etc/systemd/system/pushok-agent.service
test ! -e /etc/pushok-agent.pub
cp -a /etc/caddy/Caddyfile /etc/caddy/Caddyfile.before-pushok-agent
install -d -m755 /opt/pushok-agent
cat > /etc/pushok-agent.pub <<'PUB'
-----BEGIN PUBLIC KEY-----
MCowBQYDK2VwAyEAZtWzviEcuxawqtKC7LN7x+MO/N3KWy1/f7on+uGiBKk=
-----END PUBLIC KEY-----
PUB
chmod 644 /etc/pushok-agent.pub
cat > /opt/pushok-agent/api.py <<'PY'
import os, json, time, re, hashlib, subprocess, tempfile, sqlite3, urllib.request, threading, base64
from pathlib import Path
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
RUNTIME=Path("/run/pushok-agent")
STATE=Path(os.environ["STATE_DIRECTORY"])
KEY=(Path(os.environ["CREDENTIALS_DIRECTORY"])/"token").read_text().strip()
PUBLIC="/etc/pushok-agent.pub"
LOCK=threading.Lock()
ACTIONS={"backup","restart","install_docker"}
def verify(method,path,body,headers):
    ts=headers.get("X-Pushok-Timestamp","")
    nonce=headers.get("X-Pushok-Nonce","")
    sig=headers.get("X-Pushok-Signature","")
    if not re.fullmatch(r"[0-9]{10}",ts) or abs(time.time()-int(ts))>120:return False
    if not re.fullmatch(r"[0-9a-f]{32}",nonce) or not re.fullmatch(r"[A-Za-z0-9+/=]{88}",sig):return False
    msg="\n".join((method,path,ts,nonce,hashlib.sha256(body).hexdigest())).encode()
    try:
        raw=base64.b64decode(sig,validate=True)
        if len(raw)!=64:return False
        with tempfile.TemporaryDirectory() as d:
            data=Path(d)/"data"; signature=Path(d)/"sig"
            data.write_bytes(msg);signature.write_bytes(raw)
            result=subprocess.run(["/usr/bin/openssl","pkeyutl","-verify","-pubin","-inkey",PUBLIC,"-rawin","-in",str(data),"-sigfile",str(signature)],capture_output=True,timeout=3)
            if result.returncode:return False
        with sqlite3.connect(STATE/"nonces.sqlite3",timeout=3) as db:
            db.execute("CREATE TABLE IF NOT EXISTS nonces (nonce TEXT PRIMARY KEY, ts INTEGER)")
            db.execute("DELETE FROM nonces WHERE ts < ?", (int(time.time())-300,))
            db.execute("INSERT INTO nonces VALUES (?,?)",(nonce,int(ts)))
        return True
    except Exception:return False
def status():
    try:
        req=urllib.request.Request("http://127.0.0.1:18788/v1/status",headers={"Authorization":"Bearer "+KEY})
        with urllib.request.urlopen(req,timeout=4) as r: v=json.load(r)
    except Exception:v={"app_healthy":False}
    v["host"]="vm183730"
    v["docker_active"]=subprocess.run(["/usr/bin/systemctl","is-active","--quiet","docker.service"],timeout=3).returncode==0
    v["pending"]=(RUNTIME/"request").exists()
    try:v["last_job"]=json.loads(Path("/run/pushok-agent-job.json").read_text())
    except Exception:v["last_job"]=None
    return v
class Handler(BaseHTTPRequestHandler):
    def send(self,code,body):
        b=json.dumps(body).encode();self.send_response(code)
        self.send_header("Content-Type","application/json");self.send_header("Cache-Control","no-store");self.send_header("Content-Length",str(len(b)));self.end_headers();self.wfile.write(b)
    def do_GET(self):
        if self.path!="/agent/v1/status":self.send(404,{"error":"not found"});return
        if not verify("GET",self.path,b"",self.headers):self.send(401,{"error":"invalid signature"});return
        self.send(200,status())
    def do_POST(self):
        if self.path!="/agent/v1/task":self.send(404,{"error":"not found"});return
        try:
            n=int(self.headers.get("Content-Length","0"))
            if not 0<n<=1024:raise ValueError()
            body=self.rfile.read(n)
        except Exception:self.send(400,{"error":"invalid body"});return
        if not verify("POST",self.path,body,self.headers):self.send(401,{"error":"invalid signature"});return
        try:
            data=json.loads(body);action=data["action"]
            if set(data)!={"action"} or action not in ACTIONS:raise ValueError()
        except Exception:self.send(400,{"error":"invalid action"});return
        with LOCK:
            pending=RUNTIME/"request"
            try:busy=json.loads(Path("/run/pushok-agent-job.json").read_text()).get("state")=="running"
            except Exception:busy=False
            if busy or pending.exists():self.send(409,{"error":"busy"});return
            p=RUNTIME/"request.tmp";p.write_text(action);os.replace(p,pending)
        self.send(202,{"queued":action})
    def log_message(self,*args):pass
ThreadingHTTPServer(("127.0.0.1",18790),Handler).serve_forever()
PY
cat > /opt/pushok-agent/worker.py <<'PY'
import os, stat, json, subprocess, time, socket
from pathlib import Path
p=Path("/run/pushok-agent/request")
def record(action,state,ok=None,detail=""):
    tmp=Path("/run/pushok-agent-job.tmp")
    tmp.write_text(json.dumps({"action":action,"state":state,"ok":ok,"detail":detail,"utc":time.strftime("%Y-%m-%dT%H:%M:%SZ",time.gmtime())}))
    tmp.chmod(0o644);os.replace(tmp,"/run/pushok-agent-job.json")
try:
    fd=os.open(p,os.O_RDONLY|os.O_NOFOLLOW|os.O_NONBLOCK)
    with os.fdopen(fd,"rb") as f:
        if not stat.S_ISREG(os.fstat(f.fileno()).st_mode):raise ValueError()
        action=f.read(40).decode()
except Exception:action=""
jobs={"backup":[["/usr/bin/systemctl","start","pushok-backup.service"]],"restart":[["/usr/bin/systemctl","restart","pushok-stage.service"]],"install_docker":[["/usr/bin/apt-get","update"],["/usr/bin/apt-get","install","-y","--no-install-recommends","docker.io","docker-compose-v2"],["/usr/bin/systemctl","enable","--now","docker.service"]]}
if action in jobs and socket.gethostname().split(".")[0]=="vm183730":
    record(action,"running")
    try:p.unlink()
    except FileNotFoundError:pass
    ok=True;detail=""
    for cmd in jobs[action]:
        try:
            r=subprocess.run(cmd,timeout=900,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,env={**os.environ,"DEBIAN_FRONTEND":"noninteractive"})
            if r.returncode:ok=False;detail=f"{cmd[0]} returned {r.returncode}";break
        except Exception as e:ok=False;detail=type(e).__name__;break
    record(action,"finished",ok,detail)
else:
    try:p.unlink()
    except FileNotFoundError:pass
PY
chmod 644 /opt/pushok-agent/*.py
python3 -m py_compile /opt/pushok-agent/*.py
cat > /etc/systemd/system/pushok-agent.service <<'UNIT'
[Unit]
Description=Signed restricted Pushok agent API
After=pushok-management.service
[Service]
DynamicUser=yes
StateDirectory=pushok-agent
StateDirectoryMode=0700
RuntimeDirectory=pushok-agent
RuntimeDirectoryMode=0700
LoadCredential=token:/etc/pushok-management.token
ExecStart=/usr/bin/python3 -B /opt/pushok-agent/api.py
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
cat > /etc/systemd/system/pushok-agent-job.service <<'UNIT'
[Unit]
Description=Run only approved Pushok agent tasks
[Service]
Type=oneshot
TimeoutStartSec=25min
ExecStart=/usr/bin/python3 -B /opt/pushok-agent/worker.py
UNIT
cat > /etc/systemd/system/pushok-agent-job.path <<'UNIT'
[Path]
PathExists=/run/pushok-agent/request
Unit=pushok-agent-job.service
[Install]
WantedBy=multi-user.target
UNIT
chmod 644 /etc/systemd/system/pushok-agent.service /etc/systemd/system/pushok-agent-job.service /etc/systemd/system/pushok-agent-job.path
# Only edit the previously created control vhost; do not touch any other vhost.
python3 - <<'PY'
from pathlib import Path
import re
p=Path("/etc/caddy/Caddyfile")
s=p.read_text()
pat=r"control\.pushok\.shop\s*\{\s*reverse_proxy\s+127\.0\.0\.1:18789\s*\}"
new="control.pushok.shop {\n    handle /agent/v1/* {\n        reverse_proxy 127.0.0.1:18790\n    }\n    handle {\n        reverse_proxy 127.0.0.1:18789\n    }\n}"
s,n=re.subn(pat,new,s)
if n!=1:raise SystemExit("Unexpected Caddy control config; stopping")
Path("/etc/caddy/Caddyfile.agent-new").write_text(s)
PY
chmod 644 /etc/caddy/Caddyfile.agent-new
caddy validate --config /etc/caddy/Caddyfile.agent-new --adapter caddyfile
systemctl daemon-reload
systemctl enable --now pushok-agent.service pushok-agent-job.path
mv /etc/caddy/Caddyfile.agent-new /etc/caddy/Caddyfile
systemctl reload caddy
systemctl is-active pushok-agent.service pushok-agent-job.path caddy
for i in {1..10}; do
    code=$(curl -sS --max-time 5 -o /dev/null -w '%{http_code}' https://control.pushok.shop/agent/v1/status || true)
    if [[ "$code" = 401 ]]; then echo "PUSHOK AGENT: READY; signature required"; exit 0; fi
    sleep 2
done
echo "Check agent HTTPS route and logs"; exit 2
