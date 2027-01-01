#!/bin/bash
set -Eeuo pipefail
umask 077
[[ $(id -u) = 0 && $(hostname -s) = vm183730 ]] || { echo "Wrong VPS"; exit 1; }
systemctl is-active --quiet pushok-agent.service
test -f /opt/pushok-agent/api.py
test -f /opt/pushok-agent/worker.py
test ! -e /opt/pushok-infra
test ! -e /etc/pushok-infra
install -d -m700 /opt/pushok-infra /etc/pushok-infra
install -d -m700 /var/backups/pushok-infra
cp -a /opt/pushok-agent/api.py /opt/pushok-infra/api-v1.py
cp -a /opt/pushok-agent/worker.py /opt/pushok-infra/worker-v1.py
python3 -c 'import secrets;print(secrets.token_hex(24))' > /etc/pushok-infra/web-password
chmod 600 /etc/pushok-infra/web-password
cat > /opt/pushok-infra/diagnose.py <<'PY'
import os,json,subprocess,time,shutil,tempfile
from pathlib import Path
def run(args,t=5):
    try:
        p=subprocess.run(args,timeout=t,capture_output=True,text=True)
        return p.returncode,p.stdout.strip()
    except Exception:return 1,""
def active(unit):return run(["/usr/bin/systemctl","is-active","--quiet",unit])[0]==0
ok=run(["/usr/bin/docker","info","--format","{{.ServerVersion}}"])[0]==0
result={"utc":time.strftime("%Y-%m-%dT%H:%M:%SZ",time.gmtime()),
        "docker_systemd_active":active("docker.service"),"docker_engine_ok":ok,
        "docker_server_version":run(["/usr/bin/docker","info","--format","{{.ServerVersion}}"])[1] if ok else "",
        "compose_version":run(["/usr/bin/docker","compose","version","--short"])[1],
        "pushok_active":active("pushok-stage.service"),
        "caddy_active":active("caddy.service"),
        "backup_timer_active":active("pushok-backup.timer"),
        "disk_free_bytes":shutil.disk_usage("/").free}
if ok:
    result["containers"]=run(["/usr/bin/docker","ps","-a","--format","{{.Names}} | {{.Status}}"],10)[1].splitlines()
fd,name=tempfile.mkstemp(prefix="pushok-infra-status-",dir="/run")
with os.fdopen(fd,"w") as f:json.dump(result,f)
os.chmod(name,0o644);os.replace(name,"/run/pushok-infra-status.json")
PY
cat > /opt/pushok-infra/tasks.sh <<'TASKS'
#!/bin/bash
set -Eeuo pipefail
umask 077
[[ $(id -u) = 0 && $(hostname -s) = vm183730 ]]
base=/opt/pushok-infra
trap 'python3 /opt/pushok-infra/diagnose.py || true' EXIT
export DEBIAN_FRONTEND=noninteractive
check_docker() { docker info >/dev/null; docker compose version >/dev/null; }
auth_hash() { caddy hash-password --plaintext "$(cat /etc/pushok-infra/web-password)"; }
# Add only a known new hostname, never replace pre-existing configuration.
publish() {
  local h="$1" port="$2" hash d
  case "$h:$port" in postiz.pushok.shop:4007|analytics.pushok.shop:18081|market.pushok.shop:18787|studio.pushok.shop:18787|admin.pushok.shop:18787) ;; *) return 1;; esac
  [[ $(getent ahostsv4 "$h" | awk '{print $1}' | sort -u) = 48.102.12.59 ]]
  if grep -Fq "$h" /etc/caddy/Caddyfile; then
    # Existing route is not overwritten.
    return 0
  fi
  hash=$(auth_hash)
  d=$(mktemp /etc/caddy/Caddyfile.pushok.XXXXXX)
  cat /etc/caddy/Caddyfile > "$d"
  printf '\n%s {\n    basicauth {\n        owner %s\n    }\n    reverse_proxy 127.0.0.1:%s\n}\n' "$h" "$hash" "$port" >> "$d"
  chmod 644 "$d"
  caddy validate --config "$d" --adapter caddyfile
  cp -a /etc/caddy/Caddyfile /etc/caddy/Caddyfile.pushok-infra.previous
  mv "$d" /etc/caddy/Caddyfile
  if ! systemctl reload caddy; then
    cp -a /etc/caddy/Caddyfile.pushok-infra.previous /etc/caddy/Caddyfile
    systemctl reload caddy || true
    return 1
  fi
}
case "${1:-}" in
  diagnose) python3 "$base/diagnose.py" ;;
  repair_docker)
    systemctl enable --now docker.service
    check_docker
    ;;
  deploy_postiz)
    check_docker
    d="$base/postiz"
    if [[ ! -e "$d/compose.yaml" ]]; then
      install -d -m700 "$d" "$d/dynamicconfig"
      upstream=https://raw.githubusercontent.com/gitroomhq/postiz-docker-compose/dd4969e5e694cd009619a0d53cff14c21104580b
      curl -fsSL --retry 3 "$upstream/docker-compose.yaml" -o "$d/upstream.yaml"
      curl -fsSL --retry 3 "$upstream/dynamicconfig/development-sql.yaml" -o "$d/dynamicconfig/development-sql.yaml"
      echo "6716c1d47054699ee0d6760f30986304659ff3167ea461493568dd21eedbc4fa  $d/upstream.yaml" | sha256sum -c -
      echo "7bf93f05a292f3fd12605fe0f7df2956ccd88ffedabc134109a75c154a173788  $d/dynamicconfig/development-sql.yaml" | sha256sum -c -
      python3 - "$d" <<'PY'
import pathlib,secrets,sys
d=pathlib.Path(sys.argv[1]);s=(d/"upstream.yaml").read_text()
pw=secrets.token_hex(24);tpw=secrets.token_hex(24);jwt=secrets.token_hex(48)
for old,new in (("http://localhost:4007","https://postiz.pushok.shop"),("random string that is unique to every install - just type random characters here!",jwt),("postiz-password",pw),("POSTGRES_PASSWORD: temporal","POSTGRES_PASSWORD: "+tpw),("POSTGRES_PWD=temporal","POSTGRES_PWD="+tpw),('"4007:5000"','"127.0.0.1:4007:5000"')):
    if old not in s:raise SystemExit("Unexpected upstream template")
    s=s.replace(old,new)
(d/"compose.yaml").write_text(s)
(d/"dynamicconfig/development-sql.yaml").write_text("limit.maxIDLength:\n  - value: 255\n    constraints: {}\n")
PY
    fi
    cd "$d"
    docker compose -p pushok-postiz config -q
    docker compose -p pushok-postiz up -d --wait --wait-timeout 420
    publish postiz.pushok.shop 4007
    ;;
  deploy_matomo)
    check_docker
    d="$base/matomo"
    install -d -m700 "$d"
    if [[ ! -e "$d/.env" ]]; then
      python3 - "$d" <<'PY'
from pathlib import Path
import secrets,sys
p=Path(sys.argv[1])/".env"
p.write_text("MARIADB_PASSWORD="+secrets.token_hex(24)+"\nMARIADB_ROOT_PASSWORD="+secrets.token_hex(24)+"\n")
p.chmod(0o600)
PY
    fi
    if [[ ! -e "$d/compose.yaml" ]]; then
      cat > "$d/compose.yaml" <<'YAML'
services:
  db:
    image: mariadb:11.4
    restart: unless-stopped
    command: --max-allowed-packet=64MB
    environment:
      MARIADB_DATABASE: matomo
      MARIADB_USER: matomo
      MARIADB_PASSWORD: ${MARIADB_PASSWORD}
      MARIADB_ROOT_PASSWORD: ${MARIADB_ROOT_PASSWORD}
    volumes:
      - db:/var/lib/mysql
    healthcheck:
      test: ["CMD", "healthcheck.sh", "--connect", "--innodb_initialized"]
      interval: 10s
      timeout: 5s
      retries: 12
  app:
    image: matomo:5-apache
    restart: unless-stopped
    depends_on:
      db:
        condition: service_healthy
    environment:
      MATOMO_DATABASE_HOST: db
      MATOMO_DATABASE_ADAPTER: mysql
      MATOMO_DATABASE_DBNAME: matomo
      MATOMO_DATABASE_USERNAME: matomo
      MATOMO_DATABASE_PASSWORD: ${MARIADB_PASSWORD}
      MATOMO_DATABASE_TABLES_PREFIX: matomo_
    volumes:
      - matomo:/var/www/html
    ports:
      - "127.0.0.1:18081:80"
volumes:
  db:
  matomo:
YAML
    fi
    cd "$d"
    docker compose -p pushok-matomo config -q
    docker compose -p pushok-matomo up -d --wait --wait-timeout 300
    for i in {1..30}; do curl -fsS --max-time 5 http://127.0.0.1:18081/ >/dev/null && break; sleep 2; done
    curl -fsS --max-time 8 http://127.0.0.1:18081/ >/dev/null
    publish analytics.pushok.shop 18081
    ;;
  publish_preview)
    systemctl is-active --quiet pushok-stage.service
    for h in market.pushok.shop studio.pushok.shop admin.pushok.shop; do publish "$h" 18787; done
    ;;
  configure_os_updates)
    systemctl enable --now apt-daily.timer apt-daily-upgrade.timer
    ;;
  backup_infra)
    systemctl start pushok-backup.service
    check_docker
    tmp=$(mktemp -d /var/backups/pushok-infra/.tmp.XXXXXX)
    trap 'rm -rf "$tmp"; python3 /opt/pushok-infra/diagnose.py || true' EXIT
    if [[ -f "$base/postiz/compose.yaml" ]] && [[ $(docker inspect -f '{{.State.Running}}' postiz-postgres 2>/dev/null || true) = true ]]; then
      docker exec postiz-postgres pg_dump -U postiz-user -d postiz-db-local -Fc > "$tmp/postiz.dump"
    fi
    if [[ $(docker inspect -f '{{.State.Running}}' temporal-postgresql 2>/dev/null || true) = true ]]; then
      docker exec temporal-postgresql pg_dumpall -U temporal > "$tmp/temporal.sql"
    fi
    if [[ -f "$base/matomo/compose.yaml" ]]; then
      (cd "$base/matomo"; docker compose -p pushok-matomo exec -T db sh -c 'mariadb-dump --single-transaction -u matomo -p"$MARIADB_PASSWORD" matomo') > "$tmp/matomo.sql"
    fi
    stamp=$(date -u +%Y%m%dT%H%M%SZ)
    tar -C "$tmp" -czf "/var/backups/pushok-infra/databases-$stamp.tar.gz" .
    find /var/backups/pushok-infra -maxdepth 1 -type f -name "databases-*.tar.gz" -mtime +14 -delete
    ;;
  *) exit 2 ;;
esac
TASKS
chmod 700 /opt/pushok-infra/tasks.sh
python3 - <<'PY'
from pathlib import Path
p=Path("/opt/pushok-agent/api.py")
s=p.read_text()
old='ACTIONS={"backup","restart","install_docker"}'
new='ACTIONS={"backup","restart","install_docker","diagnose","repair_docker","deploy_postiz","deploy_matomo","publish_preview","configure_os_updates","backup_infra"}'
assert s.count(old)==1
s=s.replace(old,new)
old='    v["pending"]=(RUNTIME/"request").exists()'
new='    try:\n        v["infra"]=json.loads(Path("/run/pushok-infra-status.json").read_text())\n        v["docker_active"]=v["infra"]["docker_engine_ok"]\n    except Exception:\n        v["infra"]=None\n    v["pending"]=(RUNTIME/"request").exists()'
assert s.count(old)==1
s=s.replace(old,new)
p.write_text(s)
p=Path("/opt/pushok-agent/worker.py")
s=p.read_text()
old='if action in jobs and socket.gethostname().split(".")[0]=="vm183730":'
new='for name in ("diagnose","repair_docker","deploy_postiz","deploy_matomo","publish_preview","configure_os_updates","backup_infra"):\n    jobs[name]=[["/opt/pushok-infra/tasks.sh",name]]\n'+old
assert s.count(old)==1
s=s.replace(old,new)
p.write_text(s)
PY
python3 -m py_compile /opt/pushok-agent/api.py /opt/pushok-agent/worker.py /opt/pushok-infra/diagnose.py
chmod 644 /opt/pushok-agent/api.py /opt/pushok-agent/worker.py
cat > /etc/systemd/system/pushok-infra-diagnose.service <<'UNIT'
[Unit]
Description=Read-only Pushok infrastructure diagnostics
[Service]
Type=oneshot
ExecStart=/usr/bin/python3 /opt/pushok-infra/diagnose.py
UNIT
cat > /etc/systemd/system/pushok-infra-diagnose.timer <<'UNIT'
[Unit]
Description=Periodic Pushok infrastructure status
[Timer]
OnBootSec=45s
OnUnitActiveSec=2min
[Install]
WantedBy=timers.target
UNIT
cat > /etc/systemd/system/pushok-infra-backup.service <<'UNIT'
[Unit]
Description=Daily isolated Pushok infrastructure database backups
After=docker.service
[Service]
Type=oneshot
ExecStart=/opt/pushok-infra/tasks.sh backup_infra
UNIT
cat > /etc/systemd/system/pushok-infra-backup.timer <<'UNIT'
[Unit]
Description=Daily Pushok infrastructure backups
[Timer]
OnCalendar=*-*-* 02:27:00
Persistent=true
[Install]
WantedBy=timers.target
UNIT
chmod 644 /etc/systemd/system/pushok-infra-{diagnose,backup}.{service,timer}
systemctl daemon-reload
systemctl enable --now pushok-infra-diagnose.timer pushok-infra-backup.timer
python3 /opt/pushok-infra/diagnose.py
systemctl restart pushok-agent.service
systemctl is-active pushok-agent.service pushok-agent-job.path
echo 'PUSHOK INFRA: READY; permitted tasks extended; no other VPS touched.'
