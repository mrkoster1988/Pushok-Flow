"""Activate public beta on the new Pushok host only."""
import os, re, json, socket, time, subprocess as sp, tempfile, shutil
from pathlib import Path
def guard(ok,reason):
    if not ok: raise RuntimeError(reason)
HTML='<!doctype html><html lang="ru"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Пушок — мастерские и магазин</title>\n<style>\n*{box-sizing:border-box}body{margin:auto;max-width:1060px;background:#faf6ee;color:#153f35;padding:0 5vw 36px;font:17px/1.48 system-ui}header,footer{display:flex;justify-content:space-between;align-items:center;padding:22px 0}strong,h1,h2{font-family:Georgia,serif;font-weight:500;line-height:1.04;margin:0}strong{font-size:34px;font-weight:bold}small{font-size:13px;border:1px solid #c1ccbd;border-radius:20px;padding:5px 10px}main{background:#154c40;color:#fff9ed;border-radius:28px;display:grid;grid-template-columns:1.15fr 1fr;overflow:hidden}img{width:100%;height:100%;min-height:290px;object-fit:cover}article{padding:clamp(23px,4vw,48px)}h1{font-size:clamp(39px,5vw,63px)}a{color:inherit;text-underline-offset:4px}article a{background:#ffdeaa;color:#173c33;display:inline-block;padding:13px 22px;text-decoration:none;font-weight:600;border-radius:28px}section{display:grid;grid-template-columns:1fr 1fr;gap:14px;margin-top:18px}section a{padding:24px;background:white;text-decoration:none;border-radius:22px}section a:last-child{background:#f2dfd8}h2{font-size:28px;margin-bottom:12px}footer{font-size:14px}a:hover{outline:2px solid #bc8358}@media(max-width:640px){main,section{grid-template-columns:1fr}img{min-height:0;height:175px;grid-row:1}body{font-size:16px}footer{display:block}footer a{display:block;margin-top:12px}}\n</style>\n<header><strong>Пушок</strong><small>Открытое тестирование</small></header>\n<main><article><h1>Вещи, за которыми люди</h1><p>Знакомьтесь с мастерами, выбирайте работы и обсуждайте свои идеи напрямую с автором.</p><a href="https://market.pushok.shop/">В магазин →</a></article><img src="https://market.pushok.shop/art3.webp" alt="Кружка и свеча с декором"></main>\n<section><a href="https://market.pushok.shop/#profile"><h2>Покупателям ↗</h2>Избранное, заявки и переписка с мастерами</a><a href="https://studio.pushok.shop/"><h2>Мастерам ↗</h2>Открыть мастерскую, добавить изделия и принять заказ</a></section>\n<footer>Первые витрины наполняются. Онлайн-оплата отключена.<a href="https://market.pushok.shop/#feed">Сообщество →</a></footer></html>\n'
def edit(s):
    def switch(host,before,after):
        nonlocal s
        target=host+" {\n"+before+"\n}"
        guard(s.count(target)==1,"Unexpected config for "+host)
        s=s.replace(target,host+" {\n"+after+"\n}")
    redirect="    redir https://market.pushok.shop{uri} 302"
    header='    header X-Robots-Tag "noindex, nofollow"'
    switch("pushok.shop",header+"\n"+redirect,header+"\n    root * /srv/pushok-home300\n    file_server")
    switch("www.pushok.shop",redirect,"    redir https://pushok.shop{uri} 302")
    switch("studio.pushok.shop",'    redir "https://market.pushok.shop/#studio" 302',"    reverse_proxy 127.0.0.1:18787")
    return s
def run(*cmd):
    return sp.check_output(cmd,timeout=30)
def check(host,code,path='/',dest=None):
    raw=run('curl','-sS','--noproxy','*','--max-time','8','--resolve',host+':443:127.0.0.1','-w','\n%{http_code}\n%{redirect_url}','https://'+host+path)
    data,status,url=raw.rsplit(b'\n',2)
    guard(int(status)==code and (not dest or url.decode()==dest),host+' unexpected '+str(status))
    if host=='pushok.shop':guard(data==HTML.encode(),'Homepage mismatch')
    if path=='/api/state':
        state=json.loads(data)
        guard(state.get('studioBuild',0)>=300 and not any(state.get(k) for k in ('user','orders','notifications','team','adLinks','tgQueue','adDrafts','materials','profits')),'Invalid public state')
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
    check('studio.pushok.shop',302,dest='https://market.pushok.shop/#studio')
    home=Path('/srv/pushok-home300')
    guard(home.resolve()==home and not home.is_symlink(),'Unexpected home path')
    if not home.exists():
        home.mkdir()
        (home/'index.html').write_text(HTML)
        (home/'index.html').chmod(0o644)
        home.chmod(0o755)
    guard(list(home.iterdir())==[home/'index.html'] and not (home/'index.html').is_symlink() and (home/'index.html').read_text()==HTML,'Unexpected files')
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
                check('pushok.shop',200)
                check('market.pushok.shop',200,'/api/state')
                check('www.pushok.shop',302,dest='https://pushok.shop/')
                check('studio.pushok.shop',200)
                check('studio.pushok.shop',200,'/api/state')
                break
            except (RuntimeError,sp.SubprocessError):
                if attempt==29:raise
                time.sleep(4)
        protected()
        check('market.pushok.shop',200)
    except BaseException:
        if f.read_bytes()==new:replace(old);print('ROLLED BACK')
        raise
    print('PUSHOK DOMAINS READY')
if __name__=='__main__':main()
