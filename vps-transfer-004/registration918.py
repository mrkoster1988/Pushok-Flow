"""One-time MAS registration switch for vm183730. No other services or permissions change."""
import os, re, json, socket, time, subprocess as sp, tempfile, stat, fcntl
from pathlib import Path
import yaml

def need(ok,msg):
    if not ok: raise SystemExit(msg)

def patch(src):
    cfg=yaml.safe_load(src)
    need(isinstance(cfg,dict) and 'matrix' in cfg and 'http' in cfg,'Unknown MAS configuration')
    need(cfg['matrix'].get('homeserver')=='matrix.pushok.shop','Wrong Matrix host')
    need(cfg.get('passwords',{}).get('enabled',True) is True,'Password login disabled')
    acc=cfg.get('account',{})
    need(isinstance(acc,dict),'Unexpected account format')
    if acc.get('password_registration_enabled') is True:return src
    if 'account' not in cfg:
        need(not re.search(r'(?m)^\.\.\.',src),'Explicit document end')
        dst=src.rstrip('\n')+'\naccount:\n  password_registration_enabled: true\n'
    else:
        section=re.search(r'(?m)^account:[ \t]*(?:#.*)?\n((?:[ \t].*\n|\n|#.*\n)*)',src+'\n')
        need(section and len(re.findall(r'(?m)^account:',src))==1,'Unsupported account layout')
        body=section[1]
        if 'password_registration_enabled' in acc:
            dst,n=re.subn(r'(?m)^([ \t]+password_registration_enabled:[ \t]*)false(?=[ \t]*(?:#.*)?$)',r'\g<1>true',src)
            need(n==1,'Unsupported registration flag')
        else:
            indent=re.search(r'(?m)^( +)\w',body)
            i=section.start(1)
            dst=src[:i]+(indent[1] if indent else '  ')+'password_registration_enabled: true\n'+src[i:]
    cfg.setdefault('account',{})['password_registration_enabled']=True
    need(yaml.safe_load(dst)==cfg,'Configuration mismatch')
    return dst

def cmd(*args):
    return sp.check_output(args,timeout=60,stderr=sp.DEVNULL,text=True).strip()

def registration_html918(html):
    import re
    return bool(re.search(r"""<div\s+[^>]*\bid=["']register-form["']""",html,re.I) or
                (re.search(r'<form\b',html,re.I) and re.search(r"""(?:action=["'][^"']*/register|name=["']password_confirm|<title>[^<]*(?:register|create account|регистрац))""",html,re.I)))

def ready():
    for i in range(25):
        try:
            html=cmd('curl','-sS','-w','\n%{http_code}','--noproxy','*','--max-time','3','--resolve','id.pushok.shop:443:127.0.0.1','https://id.pushok.shop/register')
            body,_,status=html.rpartition('\n')
            if status=='200' and registration_html918(body):return True
            if i in (0,10,24):print('Registration check HTTP',status,flush=True)
        except sp.SubprocessError:pass
        time.sleep(2)
    return False

def main():
    need(os.geteuid()==0 and socket.gethostname().split('.')[0]=='vm183730' and ' 48.102.12.59/' in cmd('ip','-4','-o','addr'),'Only vm183730')
    os.umask(0o077)
    root=Path('/opt/pushok-element')
    need(root.resolve()==root and root.stat().st_uid==0,'Check Element directory')
    lock=open('/run/pushok-registration917.lock','a')
    fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
    ids=cmd('docker','ps','--filter','label=com.docker.compose.service=mas','-q').split()
    need(len(ids)==1,'Expected one MAS service')
    cid=ids[0]
    meta=json.loads(cmd('docker','inspect',cid))[0]
    need(meta['Config']['Labels']['com.docker.compose.project.working_dir']==str(root),'Wrong Compose project')
    files=[]
    for mount in meta['Mounts']:
        p=Path(mount['Source'])
        if mount['Type']!='bind' or root not in p.parents or p.resolve()!=p:continue
        for f in ([p] if p.is_file() else list(p.glob('*.y*ml'))):
            if f.resolve()!=f or not f.is_file() or f.stat().st_size>1048576:continue
            if f.suffix not in ('.yaml','.yml'):continue
            src=f.read_text()
            if re.search('(?m)^matrix:',src) and re.search('(?m)^http:',src):files.append(f)
    need(len(files)==1,'Expected one MAS configuration under /opt/pushok-element')
    f=files[0]
    with f.open('r+b') as out:
        fcntl.flock(out,fcntl.LOCK_EX|fcntl.LOCK_NB)
        need(not os.fstat(out.fileno()).st_mode & 0o022,'Unsafe config permissions')
        old=out.read()
        new=patch(old.decode()).encode()
        if new==old:
            need(ready(),'Registration already enabled but form unavailable')
            print('PUSHOK ID REGISTRATION READY')
            return
        dest=Path(tempfile.mkdtemp(dir='/opt/pushok-infra',prefix='before-id918-'))/'mas.yaml'
        dest.write_bytes(old)
        print('Local rollback',dest,flush=True)
        def apply(data):
            out.seek(0)
            out.write(data)
            out.truncate()
            out.flush()
            os.fsync(out.fileno())
            cmd('docker','restart',cid)
        try:
            apply(new)
            need(ready(),'Registration form not available')
        except BaseException:
            apply(old)
            print('Restored previous MAS config')
            raise
        print('PUSHOK ID REGISTRATION READY')
if __name__=='__main__':main()
