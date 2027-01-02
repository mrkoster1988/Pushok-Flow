"""Outbound Pushok ID mail, vm183730 only. No public SMTP listener."""
import os,sys,stat,subprocess as sp,json,yaml,re,socket,tempfile,time,fcntl,ipaddress,base64
from pathlib import Path as P
ROOT=P('/opt/pushok-element')
M=P('/opt/pushok-infra/mail920')
IMAGE='boky/postfix:5.2.1@sha256:0632783c64183446c4edeae9092a2e015fdc0c4e8a3976bdf8878a7fc2146361'
def need(ok,msg):
    if not ok:raise SystemExit(msg)
def run(*args,timeout=120):
    return sp.check_output(args,cwd=ROOT,text=True,timeout=timeout,stderr=sp.DEVNULL).strip()
def patch(c,y,net):
    old=yaml.safe_load(c)
    mas=old['services']['mas']
    need(not mas.get('networks') and not mas.get('network_mode') and not old.get('networks') and 'idmail920' not in old['services'],'Unexpected Compose networks')
    need(c.count('\n  mas:\n')==1 and not re.search('(?m)^networks:|^\\.\\.\\.',c),'Unexpected Compose layout')
    c=c.replace('\n  mas:\n','\n  mas:\n    networks: [default, idmail920net]\n')
    c=c.rstrip()+'''
  idmail920:
    image: '''+IMAGE+'''
    restart: unless-stopped
    networks: [idmail920net]
    volumes:
      - /opt/pushok-infra/mail920/keys:/etc/opendkim/keys
      - /opt/pushok-infra/mail920/queue:/var/spool/postfix
    environment:
      ALLOWED_SENDER_DOMAINS: pushok.shop
      POSTFIX_myhostname: mail.pushok.shop
      POSTFIX_mynetworks: "127.0.0.0/8,''' + net + '''"
      POSTFIX_inet_protocols: ipv4
      POSTFIX_smtp_tls_security_level: encrypt
      POSTFIX_maximal_queue_lifetime: 30m
      POSTFIX_milter_default_action: tempfail
      DKIM_SELECTOR: id920
      DKIM_BACKEND: opendkim
networks:
  idmail920net:
    ipam:
      config:
        - subnet: '''+net+'\n'
    doc=yaml.safe_load(c)
    del doc['services']['idmail920'],doc['networks'],doc['services']['mas']['networks']
    need(doc==old,'Unrelated service changed')
    cfg=yaml.safe_load(y)
    need(cfg['matrix']['homeserver']=='matrix.pushok.shop' and cfg['http']['public_base'].rstrip('/')=='https://id.pushok.shop','Wrong MAS')
    need(cfg['account']['password_registration_enabled'],'Check registration')
    need(cfg.get('email',{}).get('transport','blackhole')=='blackhole','Existing email service')
    cfg['email']=dict(transport='smtp',hostname='idmail920',port=587,mode='plain',reply_to='support@pushok.shop',**{'from':'Pushok ID <support@pushok.shop>'})
    cfg['account']['password_registration_email_required']=True
    data=yaml.safe_dump(cfg,allow_unicode=True)
    need(yaml.safe_load(data)==cfg,'MAS config mismatch')
    return c,data
def write(p,b):
    st=p.stat()
    with tempfile.NamedTemporaryFile(dir=p.parent,delete=False) as t:
        t.write(b);t.flush();os.fsync(t.fileno())
        os.fchown(t.fileno(),st.st_uid,st.st_gid);os.fchmod(t.fileno(),stat.S_IMODE(st.st_mode))
    os.replace(t.name,p)
def main():
    os.umask(0o077)
    for k in ('DOCKER_HOST','DOCKER_CONTEXT','COMPOSE_FILE','COMPOSE_PROJECT_NAME'):os.environ.pop(k,None)
    need(os.geteuid()==0 and socket.gethostname().split('.')[0]=='vm183730' and ' 48.102.12.59/' in run('ip','-4','-o','addr'),'Only vm183730')
    f=ROOT/'mas.yaml';c=ROOT/'compose.yaml'
    for p in (ROOT,c,f,M.parent):
        need(p.resolve()==p and p.stat().st_uid==0 and not p.stat().st_mode&0o022,'Unsafe path '+str(p))
    lock=open(M.parent/'direct.lock','a');fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
    dc=['docker','compose','--env-file',str(ROOT/'.env'),'-p','pushok_element','-f',str(c)]
    cid=run(*dc,'ps','-q','mas')
    need(re.fullmatch('[a-f0-9]{12,64}',cid),'Expected MAS')
    meta=json.loads(run('docker','inspect',cid))[0]
    need(any(m['Source']==str(f) and m['Destination']=='/config.yaml' for m in meta['Mounts']),'Unexpected MAS file')
    need(run('docker','image','inspect','--format','{{.Id}}',meta['Config']['Image'])==meta['Image'],'Local MAS image differs')
    M.mkdir(exist_ok=True)
    need(M.resolve()==M and M.stat().st_uid==0 and M.stat().st_mode&0o077==0,'Check mail directory')
    keys=M/'keys';keys.mkdir(exist_ok=True)
    key=keys/'pushok.shop.private'
    if not key.exists():run('openssl','genrsa','-traditional','-out',str(key),'2048')
    pub=run('openssl','rsa','-in',str(key),'-pubout')
    print('Cloudflare TXT id920._domainkey  v=DKIM1; k=rsa; p='+''.join(pub.splitlines()[1:-1]),flush=True)
    need('  idmail920:' not in c.read_text(),'Check existing relay before continuing')
    used=[ipaddress.ip_network(x['Subnet']) for obj in json.loads(run('docker','network','inspect',*run('docker','network','ls','-q').split())) for x in obj['IPAM'].get('Config') or [] if x.get('Subnet')]
    used += [ipaddress.ip_network(x['dst'],strict=False) for x in json.loads(run('ip','-j','-4','route')) if x.get('dst','default')!='default']
    net=next((str(n) for n in ipaddress.ip_network('172.30.0.0/16').subnets(new_prefix=28) if not any(n.overlaps(u) for u in used if u.version==4)),None)
    need(net,'No free network')
    prev=c.read_bytes(),f.read_bytes()
    compose,config=patch(prev[0].decode(),prev[1].decode(),net)
    print('Checking outbound SMTP 25',flush=True)
    for mx in ('gmail-smtp-in.l.google.com','alt1.gmail-smtp-in.l.google.com'):
        try:
            with socket.create_connection((socket.gethostbyname(mx),25),timeout=7) as s:
                if s.recv(512).startswith(b'220'):break
        except OSError:pass
    else:raise SystemExit('Outbound SMTP TCP 25 unavailable. MAS unchanged.')
    run('docker','pull',IMAGE,timeout=300)
    dest=P(tempfile.mkdtemp(dir=M.parent,prefix='before-mail920-'))
    (dest/c.name).write_bytes(prev[0]);(dest/f.name).write_bytes(prev[1])
    print('Local rollback',dest,flush=True)
    changed=False
    def recreate():
        run(*dc,'up','-d','--no-deps','--pull','never','--force-recreate','mas')
    try:
        need((c.read_bytes(),f.read_bytes())==prev,'Configuration was updated')
        write(c,compose.encode())
        run(*dc,'config','-q')
        run(*dc,'up','-d','--no-deps','--pull','never','idmail920')
        relay=run(*dc,'ps','-q','idmail920')
        need(relay,'Relay failed')
        obj=json.loads(run('docker','inspect',relay))[0]
        need(not obj['HostConfig']['PortBindings'],'Unexpected public port')
        ip=next(iter(obj['NetworkSettings']['Networks'].values()))['IPAddress']
        import smtplib
        for _ in range(40):
            try:
                with smtplib.SMTP(ip,587,timeout=4) as smtp:
                    smtp.ehlo('mail.pushok.shop')
                    if smtp.mail('support@pushok.shop')[0]==250 and smtp.rcpt('probe@example.org')[0]==250:
                        smtp.rset();break
            except (OSError,smtplib.SMTPException):pass
            time.sleep(2)
        else:raise SystemExit('SMTP preflight failed')
        need(run('docker','exec',relay,'postconf','-h','smtpd_milters'),'No signing milter')
        write(f,config.encode());changed=True
        run(*dc,'run','--rm','--no-deps','mas','config','check')
        recreate()
        for _ in range(30):
            try:
                html=run('curl','-fsS','--noproxy','*','--max-time','3','--resolve','id.pushok.shop:443:127.0.0.1','https://id.pushok.shop/register')
                if 'id="register-form"' in html and 'password_registration_email_required":true' in html:
                    print('MAS + SMTP READY. Verify DNS and delivery.');return
            except sp.SubprocessError:pass
            time.sleep(2)
        raise SystemExit('MAS failed')
    except BaseException:
        try:run(*dc,'stop','idmail920')
        except sp.SubprocessError:pass
        write(c,prev[0])
        if changed:write(f,prev[1]);recreate()
        print('Previous configuration restored')
        raise
def temporary(y):
    d=yaml.safe_load(y)
    need(d['matrix']['homeserver']=='matrix.pushok.shop' and d['http']['public_base'].rstrip('/')=='https://id.pushok.shop','Wrong MAS')
    need(d['account']['password_registration_enabled'] is True,'Registration disabled')
    need(d.get('email',{}).get('transport','blackhole')=='blackhole','Mail configured; keep verification')
    d['account']['password_registration_email_required']=False
    b=yaml.safe_dump(d,allow_unicode=True)
    need(yaml.safe_load(b)==d,'Invalid YAML')
    return b
def switch():
    os.umask(0o077)
    for k in ('DOCKER_HOST','DOCKER_CONTEXT','COMPOSE_FILE','COMPOSE_PROJECT_NAME'):os.environ.pop(k,None)
    need(os.geteuid()==0 and socket.gethostname().split('.')[0]=='vm183730' and ' 48.102.12.59/' in run('ip','-4','-o','addr'),'Only vm183730')
    f=ROOT/'mas.yaml'
    for p in (ROOT,f,ROOT/'compose.yaml',M.parent):
        need(p.resolve()==p and p.stat().st_uid==0 and not p.stat().st_mode&0o022,'Unsafe path')
    lock=open(M.parent/'direct.lock','a');fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
    dc=['docker','compose','--env-file',str(ROOT/'.env'),'-p','pushok_element','-f',str(ROOT/'compose.yaml')]
    cid=run(*dc,'ps','-q','mas')
    need(re.fullmatch('[a-f0-9]{12,64}',cid),'Expected MAS')
    meta=json.loads(run('docker','inspect',cid))[0]
    need(any(m['Source']==str(f) and m['Destination']=='/config.yaml' for m in meta['Mounts']),'Unexpected MAS file')
    need(run('docker','image','inspect','--format','{{.Id}}',meta['Config']['Image'])==meta['Image'],'Local MAS image differs')
    old=f.read_bytes()
    new=temporary(old.decode()).encode()
    dest=P(tempfile.mkdtemp(dir=M.parent,prefix='before-id921-'))
    (dest/f.name).write_bytes(old)
    print('Local rollback',dest,flush=True)
    def restart():
        run(*dc,'up','-d','--no-deps','--pull','never','--force-recreate','mas')
    need(f.read_bytes()==old,'Concurrent change')
    try:
        write(f,new)
        run(*dc,'run','--rm','--no-deps','mas','config','check')
        restart()
        for i in range(35):
            try:
                html=run('curl','-fsS','--noproxy','*','--max-time','3','--resolve','id.pushok.shop:443:127.0.0.1','https://id.pushok.shop/register')
                if 'id="register-form"' in html and 'password_registration_email_required":false' in html:
                    print('ID921 EMAIL OPTIONAL');return
            except sp.SubprocessError:pass
            time.sleep(2)
        raise SystemExit('Registration check failed')
    except BaseException:
        write(f,old);restart();print('Previous MAS configuration restored');raise
if __name__=='__main__':
    if sys.argv[1:]==['temporary']:switch()
    elif sys.argv[1:]==['mail']:main()
    else:raise SystemExit('Specify temporary or mail')
