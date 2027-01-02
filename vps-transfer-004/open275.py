"""Activate public beta on the new Pushok host only."""
import os, re, json, socket, time, subprocess as sp, tempfile, shutil
from pathlib import Path
def guard(ok,reason):
    if not ok: raise RuntimeError(reason)
def edit(s):
    guard(not re.search(r'(?m)^\s*(?:https?://)?(?:www\.)?pushok\.shop(?:\s|,|:)',s),'Existing apex route')
    pattern=r'(?ms)^studio\.pushok\.shop \{\n(.*?)^\}'
    blocks=re.findall(pattern,s)
    guard(len(blocks)==1 and '127.0.0.1:18787' in blocks[0] and re.search(r'\bbasic_?auth\s*\{',blocks[0]),'Check studio block')
    guard(not re.search(r'(?m)^\s*(?:handle|route|import|redir|respond)\b',blocks[0]),'Custom studio rules')
    s=re.sub(pattern,'studio.pushok.shop {\n    redir "https://market.pushok.shop/#studio" 302\n}',s)
    guard(s.count('market.pushok.shop {')==1,'Check market')
    return s.rstrip()+"""

pushok.shop {
    header X-Robots-Tag "noindex, nofollow"
    redir https://market.pushok.shop{uri} 302
}
www.pushok.shop {
    redir https://market.pushok.shop{uri} 302
}
"""
def run(*cmd):
    return sp.check_output(cmd,timeout=30)
def check(host,code,path='/',dest=None):
    raw=run('curl','-sS','--noproxy','*','--max-time','8','--resolve',host+':443:127.0.0.1','-w','\n%{http_code}\n%{redirect_url}','https://'+host+path)
    data,status,url=raw.rsplit(b'\n',2)
    guard(int(status)==code and (not dest or url.decode()==dest),host+' unexpected '+str(status))
    if path=='/api/state':
        state=json.loads(data)
        guard(state.get('studioBuild',0)>=275 and not any(state.get(k) for k in ('user','orders','notifications','team','adLinks','tgQueue','adDrafts','materials','profits')),'Invalid public state')
    print(host,path,code)
def protected():
    for name in ('admin','analytics','postiz'):check(name+'.pushok.shop',401)
def main():
    os.umask(0o077)
    guard(os.getuid()==0 and socket.gethostname().split('.')[0]=='vm183730' and b' 48.102.12.59/' in run('ip','-4','-o','addr'),'Wrong VPS')
    f=Path('/etc/caddy/Caddyfile')
    guard(f.resolve()==f and f.is_file(),'Check Caddyfile')
    old=f.read_bytes()
    new=edit(old.decode()).encode()
    protected()
    check('market.pushok.shop',200,'/api/state')
    check('studio.pushok.shop',401)
    folder=Path(tempfile.mkdtemp(dir='/opt/pushok-infra',prefix='before-public-'))
    shutil.copy2(f,folder/'Caddyfile')
    print('Local rollback',folder)
    def replace(data):
        fd,name=tempfile.mkstemp(dir=f.parent)
        try:
            with os.fdopen(fd,'wb') as out:out.write(data)
            shutil.copymode(f,name)
            os.chown(name,f.stat().st_uid,f.stat().st_gid)
            run('caddy','validate','--config',name,'--adapter','caddyfile')
            os.replace(name,f)
            run('systemctl','reload','caddy')
        finally: Path(name).unlink(missing_ok=True)
    guard(f.read_bytes()==old,'Concurrent change')
    try:
        replace(new)
        protected()
        for attempt in range(30):
            try:
                check('pushok.shop',302,dest='https://market.pushok.shop/')
                check('market.pushok.shop',200,'/api/state')
                check('www.pushok.shop',302,dest='https://market.pushok.shop/')
                check('studio.pushok.shop',302,dest='https://market.pushok.shop/#studio')
                break
            except (RuntimeError,sp.SubprocessError):
                if attempt==29:raise
                time.sleep(4)
        protected()
        check('market.pushok.shop',200)
    except BaseException:
        if f.read_bytes()==new:replace(old);print('ROLLED BACK')
        raise
    print('PUSHOK PUBLIC READY')
if __name__=='__main__':main()
