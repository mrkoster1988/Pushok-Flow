#!/bin/bash
set -Eeuo pipefail
umask 077
[[ $(id -u) = 0 && $(hostname -s) = vm183730 ]] || { echo 'Wrong VPS'; exit 1; }
ip -4 -o addr show | grep -q ' 48\.102\.12\.59/' || { echo 'Wrong IPv4'; exit 1; }
base=/opt/pushok-infra
test -f "$base/tasks.sh"
test -f /opt/pushok-agent/api.py
test -f /opt/pushok-agent/worker.py
test ! -e "$base/maintenance.sh"
systemctl is-active --quiet pushok-agent.service
if systemctl is-active --quiet pushok-agent-job.service; then echo 'Agent job running; retry later'; exit 1; fi
install -d -m700 "$base/maintenance-original"
cp -a /opt/pushok-agent/{api,worker}.py "$base/maintenance-original/"
cat > "$base/maintenance.sh" <<'TASK'
#!/bin/bash
set -Eeuo pipefail
umask 077
[[ $(id -u) = 0 && $(hostname -s) = vm183730 ]]
export DEBIAN_FRONTEND=noninteractive
case "${1:-}" in
  maintenance_diagnose)
    python3 - <<'PY'
import json,os,re,subprocess,tempfile,time
from pathlib import Path
def read(args,t=20):
    try:
        p=subprocess.run(args,capture_output=True,text=True,timeout=t)
        return p.returncode,p.stdout+'\n'+p.stderr
    except (OSError,subprocess.TimeoutExpired):return 1,''
patterns={
 'postgres_auth':r'password authentication failed|authentication failed for user|28P01',
 'postgres_connect':r'connection refused|could not connect|no route to host|connection timed out',
 'schema':r'schema version|schema setup|schema update|relation .* does not exist|database .* does not exist',
 'elastic':r'elasticsearch|visibility store',
 'dynamic_config':r'dynamic.?config|yaml:|cannot unmarshal',
 'permission':r'permission denied|operation not permitted',
 'memory':r'out of memory|oomkill|cannot allocate memory',
 'invalid_config':r'invalid config|failed to load config|unable to load config|configuration error',
 'fatal':r'\bfatal\b|\bpanic\b|\berror\b',
}
result={'utc':time.strftime('%Y-%m-%dT%H:%M:%SZ',time.gmtime()),'containers':{}}
for name in ('temporal','temporal-postgresql','temporal-elasticsearch','postiz','postiz-postgres','postiz-redis','pushok-matomo-app-1','pushok-matomo-db-1'):
    rc,status=read(['docker','inspect','--format','{{.State.Status}} {{.State.ExitCode}} {{.State.OOMKilled}} {{.RestartCount}}',name])
    if rc:continue
    lr,logs=read(['docker','logs','--tail','250',name]); lines=logs.splitlines()
    result['containers'][name]={'state':status.strip(),'log_read_ok':lr==0,'indicators':{k:sum(bool(re.search(p,line,re.I)) for line in lines) for k,p in patterns.items()}}
result['reboot_required']=Path('/run/reboot-required').exists()
rc,out=read(['systemctl','show','pushok-security-update.service','-p','ActiveState','-p','Result','-p','ExecMainStatus'])
result['security_update_unit']={line.split('=',1)[0]:line.split('=',1)[1] for line in out.splitlines() if re.fullmatch(r'(ActiveState|Result|ExecMainStatus)=[A-Za-z0-9_-]+',line)}
rc,out=read(['apt-get','-s','upgrade'],60)
result['upgrade_simulation_ok']=rc==0
result['upgradable_packages']=sum(line.startswith('Inst ') for line in out.splitlines()) if rc==0 else None
fd,tmp=tempfile.mkstemp(prefix='pushok-maintenance-',dir='/run')
with os.fdopen(fd,'w') as f:json.dump(result,f)
os.chmod(tmp,0o644);os.replace(tmp,'/run/pushok-maintenance.json')
PY
    ;;
  maintenance_security)
    # Keep package transactions outside the agent worker's 900-second timeout.
    systemd-run --unit=pushok-security-update --property=Type=oneshot --remain-after-exit --no-block /opt/pushok-infra/maintenance.sh maintenance_security_run
    ;;
  maintenance_security_run)
    # No release upgrade, no reboot. Ubuntu may restart affected services.
    apt-get update
    command -v unattended-upgrade >/dev/null
    printf 'Unattended-Upgrade::Automatic-Reboot "false";\n' > /etc/apt/apt.conf.d/99-pushok-no-auto-reboot
    unattended-upgrade --verbose
    "$0" maintenance_diagnose
    ;;
  maintenance_restore)
    # Restore the latest database archive into fresh, isolated containers only.
    archive=$(find /var/backups/pushok-infra -maxdepth 1 -type f -name 'databases-*.tar.gz' -printf '%p\n' | sort | tail -1)
    [[ -n "$archive" && -s "$archive" ]]
    gzip -t "$archive"
    work=$(mktemp -d /var/backups/pushok-infra/.restore.XXXXXX)
    prefix="pushok-restore-$(date +%s)-$$"
    cleanup(){ for n in pg temporal maria; do docker rm -f -v "$prefix-$n" >/dev/null 2>&1 || true; done; rm -rf "$work"; }
    trap cleanup EXIT
    pg_restore_test(){
      local member=$1 source=$2 name=$3 mode=$4 image
      tar -xOf "$archive" "./$member" > "$work/$member"
      test -s "$work/$member"
      image=$(docker inspect --format '{{.Image}}' "$source")
      docker run -d --name "$name" --network none --env POSTGRES_USER=restoreadmin --env POSTGRES_HOST_AUTH_METHOD=trust "$image" >/dev/null
      for i in {1..60}; do docker exec "$name" pg_isready -h 127.0.0.1 -U restoreadmin -d postgres >/dev/null 2>&1 && break; sleep 2; done
      docker exec "$name" pg_isready -h 127.0.0.1 -U restoreadmin -d postgres
      if [[ "$mode" = custom ]]; then
        docker exec "$name" createdb -U restoreadmin restoredb
        docker exec -i "$name" pg_restore --exit-on-error --no-owner --no-acl -U restoreadmin -d restoredb < "$work/$member"
        docker exec "$name" psql -U restoreadmin -d restoredb -Atc "SELECT count(*) FROM pg_catalog.pg_tables WHERE schemaname NOT IN ('pg_catalog','information_schema');" >/dev/null
      else
        docker exec -i "$name" psql -X -v ON_ERROR_STOP=1 -U restoreadmin -d postgres < "$work/$member"
      fi
      docker rm -f -v "$name" >/dev/null
    }
    pg_restore_test postiz.dump postiz-postgres "$prefix-pg" custom
    pg_restore_test temporal.sql temporal-postgresql "$prefix-temporal" sql
    tar -xOf "$archive" ./matomo.sql > "$work/matomo.sql"
    test -s "$work/matomo.sql"
    image=$(docker inspect --format '{{.Image}}' pushok-matomo-db-1)
    docker run -d --name "$prefix-maria" --network none -e MARIADB_ALLOW_EMPTY_ROOT_PASSWORD=1 -e MARIADB_DATABASE=matomo "$image" >/dev/null
    for i in {1..60}; do docker exec "$prefix-maria" healthcheck.sh --connect --innodb_initialized >/dev/null 2>&1 && break; sleep 2; done
    docker exec "$prefix-maria" healthcheck.sh --connect --innodb_initialized
    docker exec -i "$prefix-maria" mariadb -u root matomo < "$work/matomo.sql"
    docker exec "$prefix-maria" mariadb -u root -e 'SHOW TABLES' matomo >/dev/null
    echo 'All three database restores completed in isolated containers'
    ;;
  *) exit 2;;
esac
TASK
chmod 700 "$base/maintenance.sh"
bash -n "$base/maintenance.sh"
python3 - <<'PY'
from pathlib import Path
actions=('maintenance_diagnose','maintenance_security','maintenance_restore')
a=Path('/opt/pushok-agent/api.py');w=Path('/opt/pushok-agent/worker.py')
s=a.read_text();t=w.read_text()
anchor='    v["pending"]=(RUNTIME/"request").exists()'
assert s.count(anchor)==1
assert s.count('ACTIONS={')==1
s=s.replace('ACTIONS={','ACTIONS={'+','.join(repr(x) for x in actions)+',',1)
s=s.replace(anchor,'    try:\n        v["maintenance"]=json.loads(Path("/run/pushok-maintenance.json").read_text())\n    except Exception:\n        v["maintenance"]=None\n'+anchor)
anchor='if action in jobs and socket.gethostname().split(".")[0]=="vm183730":'
assert t.count(anchor)==1
t=t.replace(anchor,'for name in '+repr(actions)+':\n    jobs[name]=[["/opt/pushok-infra/maintenance.sh",name]]\n'+anchor)
compile(s,str(a),'exec');compile(t,str(w),'exec')
a.write_text(s);w.write_text(t)
PY
if ! systemctl restart pushok-agent.service || ! systemctl is-active --quiet pushok-agent.service; then
  cp -a "$base/maintenance-original/"{api,worker}.py /opt/pushok-agent/
  systemctl restart pushok-agent.service
  exit 1
fi
"$base/maintenance.sh" maintenance_diagnose
echo 'PUSHOK MAINTENANCE READY; only vm183730; signed actions enabled'
