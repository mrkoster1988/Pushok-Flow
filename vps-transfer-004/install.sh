#!/bin/bash
set -Eeuo pipefail
umask 077
[[ $(id -u) = 0 && $(hostname -s) = vm183730 ]] || { echo "ERROR: run only as root on vm183730"; exit 1; }
[[ ${1:-} =~ ^[0-9a-f]{64}$ ]] || { echo "ERROR: deployment key required"; exit 1; }
for p in /opt/pushok-stage /var/lib/pushok-stage /etc/pushok-stage.env /etc/systemd/system/pushok-stage.service /opt/pushok-management /etc/pushok-management.token /var/backups/pushok-stage /usr/local/sbin/pushok-backup /etc/systemd/system/pushok-backup.service /etc/systemd/system/pushok-backup.timer /etc/systemd/system/pushok-management.service; do
  [[ ! -e "$p" && ! -L "$p" ]] || { echo "ERROR: existing deployment $p; refusing to overwrite"; exit 1; }
done
d=$(mktemp -d)
trap 'rm -rf "$d"' EXIT
export DEBIAN_FRONTEND=noninteractive
apt-get update
apt-get install -y --no-install-recommends ca-certificates curl openssl unzip python3-venv sqlite3
base=https://raw.githubusercontent.com/mrkoster1988/Pushok-Flow/62fa7e4d3c89ba1aabc5f39ae93755a47361c7d7/vps-transfer-004
for i in {00..12}; do curl --fail --silent --show-error --retry 3 "$base/part-$i.b64" -o "$d/part-$i"; done
cat "$d"/part-* | base64 -d > "$d/package.enc"
printf '%s\n' "$1" > "$d/key"
openssl enc -d -aes-256-cbc -pbkdf2 -iter 200000 -in "$d/package.enc" -out "$d/Pushok-004.zip" -pass file:"$d/key"
rm -f "$d/key"
printf '%s  %s\n' ae6eef98f9ecb05d543dc4880f7a64824ba27285bbec15611b80fff1d8cb4a40 "$d/Pushok-004.zip" | sha256sum -c -
unzip -q "$d/Pushok-004.zip" -d "$d"
cd "$d/pushok"
install -d -m 755 /opt/pushok-stage
cp -r public ./*.py ./*.json requirements.txt /opt/pushok-stage/
chmod -R a+rX /opt/pushok-stage
python3 -m venv /opt/pushok-stage/venv
/opt/pushok-stage/venv/bin/python -m pip install -r requirements.txt
cd /opt/pushok-stage
/opt/pushok-stage/venv/bin/python -B -m unittest discover
chmod -R a+rX /opt/pushok-stage
install -m 644 "$d/pushok/deploy/pushok-stage.service" /etc/systemd/system/
systemctl daemon-reload
systemctl enable --now pushok-stage.service
for i in {1..20}; do curl -fsS --max-time 2 http://127.0.0.1:18787/api/state >/dev/null && break; sleep 1; done
curl -fsS --max-time 3 http://127.0.0.1:18787/api/state >/dev/null
install -d -m 700 /var/backups/pushok-stage
install -m 600 "$d/Pushok-004.zip" /var/backups/pushok-stage/release-004.zip
cat > /usr/local/sbin/pushok-backup <<'BACKUP'
#!/bin/bash
set -Eeuo pipefail
umask 077
base=/var/backups/pushok-stage
db=/var/lib/pushok-stage/pilot.sqlite3
name="$base/pilot-$(date -u +%Y%m%dT%H%M%SZ).sqlite3"
tmp=$(mktemp "$base/.backup.XXXXXX")
trap 'rm -f "$tmp"' EXIT
test -s "$db"
sqlite3 -cmd '.timeout 15000' "$db" ".backup '$tmp'"
[[ $(sqlite3 "$tmp" 'PRAGMA integrity_check;') == ok ]]
mv "$tmp" "$name"
find "$base" -maxdepth 1 -type f -name 'pilot-*.sqlite3' -mtime +14 -delete
date -u +%FT%TZ > /run/pushok-backup-last
chmod 644 /run/pushok-backup-last
BACKUP
chmod 700 /usr/local/sbin/pushok-backup
cat > /etc/systemd/system/pushok-backup.service <<'UNIT'
[Unit]
Description=Pushok verified SQLite backup
After=pushok-stage.service
[Service]
Type=oneshot
ExecStart=/usr/local/sbin/pushok-backup
UNIT
cat > /etc/systemd/system/pushok-backup.timer <<'UNIT'
[Unit]
Description=Daily Pushok backup
[Timer]
OnCalendar=daily
Persistent=true
[Install]
WantedBy=timers.target
UNIT
install -d -m 755 /opt/pushok-management
openssl rand -hex 32 > /etc/pushok-management.token
chmod 600 /etc/pushok-management.token
cat > /opt/pushok-management/api.py <<'PY'
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import hmac, json, os, shutil, urllib.request
from pathlib import Path
KEY = (Path(os.environ["CREDENTIALS_DIRECTORY"]) / "token").read_text().strip()
class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        provided = self.headers.get("Authorization", "")
        if not hmac.compare_digest(provided, "Bearer " + KEY):
            self.send_error(401)
            return
        if self.path != "/v1/status":
            self.send_error(404)
            return
        try:
            with urllib.request.urlopen("http://127.0.0.1:18787/api/state", timeout=3) as r:
                healthy = r.status == 200
        except Exception:
            healthy = False
        p = Path("/run/pushok-backup-last")
        backup = p.read_text().strip() if p.exists() else None
        disk = shutil.disk_usage("/")
        b = json.dumps({"release":"004","app_healthy":healthy,"last_backup_utc":backup,"disk_free_bytes":disk.free}).encode()
        self.send_response(200 if healthy else 503)
        self.send_header("Content-Type","application/json")
        self.send_header("Cache-Control","no-store")
        self.send_header("Content-Length",str(len(b)))
        self.end_headers()
        self.wfile.write(b)
ThreadingHTTPServer(("127.0.0.1",18788), Handler).serve_forever()
PY
chmod 644 /opt/pushok-management/api.py
cat > /etc/systemd/system/pushok-management.service <<'UNIT'
[Unit]
Description=Pushok local read-only management API
After=pushok-stage.service
[Service]
DynamicUser=yes
LoadCredential=token:/etc/pushok-management.token
ExecStart=/usr/bin/python3 -B /opt/pushok-management/api.py
ProtectSystem=strict
ProtectHome=yes
PrivateTmp=yes
NoNewPrivileges=yes
MemoryMax=128M
TasksMax=32
Restart=on-failure
[Install]
WantedBy=multi-user.target
UNIT
chmod 644 /etc/systemd/system/pushok-{backup.service,backup.timer,management.service}
systemctl daemon-reload
systemctl enable --now pushok-backup.timer pushok-management.service
systemctl start pushok-backup.service
for i in {1..10}; do curl -fsS --max-time 2 -H "Authorization: Bearer $(cat /etc/pushok-management.token)" http://127.0.0.1:18788/v1/status && break; sleep 1; done
echo
curl -fsS --max-time 3 -H "Authorization: Bearer $(cat /etc/pushok-management.token)" http://127.0.0.1:18788/v1/status
echo
systemctl is-active pushok-stage.service pushok-management.service pushok-backup.timer
echo "PUSHOK 004: installed; API localhost:18788; local verified backup enabled."
