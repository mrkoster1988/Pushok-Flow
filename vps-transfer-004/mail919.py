"""Configure MAS SMTP on the designated Pushok host only."""
import os,sys,stat,subprocess as sp,json,yaml,re,ssl,socket,smtplib,getpass,tempfile,time,fcntl
from pathlib import Path
root=Path('/opt/pushok-element')
def check(v,msg):
    if not v:raise SystemExit(msg)
def cmd(*args):
    return sp.check_output(args,cwd=root,stderr=sp.DEVNULL,text=True,timeout=100).strip()
def config(src,user,host,port,mode,password):
    cfg=yaml.safe_load(src)
    check(cfg['matrix']['homeserver']=='matrix.pushok.shop' and cfg['http']['public_base'].rstrip('/')=='https://id.pushok.shop','Wrong MAS host')
    check(cfg['account']['password_registration_enabled'] and cfg['account'].get('password_registration_email_required',True),'Check registration settings')
    check(cfg.get('email',{}).get('transport','blackhole')=='blackhole','Mail transport already configured')
    cfg['email']=dict(transport='smtp',hostname=host,port=port,mode=mode,username=user,password=password,reply_to=user,**{'from':'Pushok ID <'+user+'>'})
    cfg['account']['password_registration_email_required']=True
    out=yaml.safe_dump(cfg,allow_unicode=True)
    check(yaml.safe_load(out)==cfg,'Configuration mismatch')
    return out.encode()
def main():
    os.umask(0o077)
    for k in ('DOCKER_HOST','DOCKER_CONTEXT','COMPOSE_FILE','COMPOSE_PROJECT_NAME'):os.environ.pop(k,None)
    check(os.geteuid()==0 and socket.gethostname().split('.')[0]=='vm183730' and ' 48.102.12.59/' in cmd('ip','-4','-o','addr'),'Only vm183730')
    f=root/'mas.yaml'
    check(f.resolve()==f and f.is_file() and not f.stat().st_mode & 0o022,'Unsafe MAS path')
    dc=['docker','compose','--env-file',str(root/'.env'),'-p','pushok_element','-f',str(root/'compose.yaml')]
    cid=cmd(*dc,'ps','-q','mas')
    check(re.fullmatch('[a-f0-9]{12,64}',cid),'Expected one running MAS')
    meta=json.loads(cmd('docker','inspect',cid))[0]
    check(any(m['Source']==str(f) and m['Destination']=='/config.yaml' for m in meta['Mounts']),'Unexpected MAS mount')
    pid=int(meta['State']['Pid'])
    check(pid>1,'Not running')
    uid=int(next(x for x in Path('/proc/%d/status'%pid).read_text().splitlines() if x.startswith('Uid:')).split()[2])
    user='support@pushok.shop'
    host='mail.pushok.shop'
    ctx=ssl.create_default_context()
    check('48.102.12.59' in socket.gethostbyname_ex(host)[2],'Check mail.pushok.shop DNS')
    def connect(port):
        client=smtplib.SMTP_SSL(host,port,timeout=10,context=ctx) if port==465 else smtplib.SMTP(host,port,timeout=10)
        if port==587:client.starttls(context=ctx)
        client.ehlo()
        if not client.has_extn('auth'):
            client.close()
            raise RuntimeError('No SMTP AUTH')
        return client
    for port in (465,587):
        try:
            with connect(port) as client:print('SMTP TLS OK',port)
            break
        except Exception as e:print('SMTP',port,type(e).__name__)
    else:
        for unit in ('postfix','dovecot','exim4','stalwart'):
            print(unit,sp.run(['systemctl','is-active','--quiet',unit]).returncode==0)
        raise SystemExit('No verified SMTP service. No changes.')
    check(sys.stdin.isatty(),'Terminal required')
    password=getpass.getpass('Пароль SMTP support@pushok.shop (ввод скрыт): ')
    check(bool(password),'No password')
    with f.open('r+b') as out:
        fcntl.flock(out,fcntl.LOCK_EX|fcntl.LOCK_NB)
        old=out.read();st=os.fstat(out.fileno())
        new=config(old,user,host,port,'tls' if port==465 else 'starttls',password)
        try:
            with connect(port) as smtp:
                smtp.login(user,password)
        except Exception:raise SystemExit('SMTP authentication failed. No changes.')
        dest=Path(tempfile.mkdtemp(dir='/opt/pushok-infra',prefix='before-mail919-'))/'mas.yaml'
        dest.write_bytes(old)
        def write(data,owner,mode):
            os.fchmod(out.fileno(),0o600)
            os.fchown(out.fileno(),owner,st.st_gid)
            out.seek(0);out.write(data);out.truncate();out.flush();os.fsync(out.fileno())
            os.fchmod(out.fileno(),mode)
        try:
            write(new,uid,0o400)
            cmd(*dc,'run','--rm','--no-deps','mas','config','check')
            cmd('docker','restart',cid)
            for _ in range(25):
                try:
                    html=cmd('curl','-fsS','--noproxy','*','--max-time','3','--resolve','id.pushok.shop:443:127.0.0.1','https://id.pushok.shop/register')
                    if 'id="register-form"' in html and 'password_registration_email_required":true' in html:
                        print('SMTP AUTH OK / MAS READY. Delivery not yet verified.');return
                except sp.SubprocessError:pass
                time.sleep(2)
            raise RuntimeError()
        except BaseException:
            write(old,st.st_uid,stat.S_IMODE(st.st_mode))
            cmd('docker','restart',cid)
            raise SystemExit('MAS failed. Previous configuration restored.')
if __name__=='__main__':main()
