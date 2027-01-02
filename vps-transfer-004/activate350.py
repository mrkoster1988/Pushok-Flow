"""Pushok 350. Only the standalone landing page and the two app login routes."""
import os, socket, hashlib, subprocess as sp, tempfile, time, json, shutil
from pathlib import Path
HTML = """<!doctype html><html lang="ru"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><meta name="robots" content="noindex"><title>Пушок — изделия ручной работы</title>
<style>
*{box-sizing:border-box}body{margin:auto;max-width:1220px;padding:0 4vw;background:#fcfaf3;color:#193e37;font:16px/1.5 system-ui}a{color:inherit;text-decoration:none}a:hover{text-decoration:underline}header,footer,nav{display:flex;align-items:center;justify-content:space-between;gap:22px}header{padding:22px 0}strong{font:bold 32px Georgia;letter-spacing:-1px}strong:before{content:'✽ ';color:#b9573e}main{display:grid;grid-template-columns:1.05fr 1fr;border-radius:32px;overflow:hidden;background:#143f36;color:#fff9ee}article{padding:clamp(28px,5vw,72px);align-self:center}small{font-size:11px;font-weight:700;letter-spacing:2px;color:#ffdaae}h1{font:normal clamp(40px,5.5vw,78px)/1.01 Georgia;margin:22px 0;letter-spacing:-.04em}p{max-width:33ch;color:#e3eee6}img{width:100%;height:100%;min-height:0;object-fit:cover}article a{background:#ffdfb6;color:#173b33;padding:14px 23px;border-radius:30px;font-weight:700;display:inline-block;margin-top:12px}section{display:grid;grid-template-columns:repeat(3,1fr);gap:14px;margin:18px 0}section a{padding:24px;border-radius:22px;background:#e6eee3}section a:nth-child(2){background:#f9e6da}section a:last-child{background:#f4ecd5}h2{font:normal 27px Georgia;margin:0 0 8px}footer{font-size:14px;padding:12px 0 32px} @media(max-width:740px){nav{font-size:14px;gap:12px}header{gap:4px;padding:15px 0}strong{font-size:24px}main,section{grid-template-columns:1fr}img{grid-row:1;height:clamp(155px,48vw,280px);object-position:50% 49%}article{padding:23px}h1{margin:12px 0}p{margin:8px 0}section{gap:10px}section a{padding:18px}footer{display:block}footer a{display:block;margin-top:12px}}
</style></head><body><header><strong>Пушок</strong><nav><a href="https://market.pushok.shop/">Магазин</a><a href="https://studio.pushok.shop/">Мастерам</a></nav></header>
<main><article><small>РУЧНАЯ РАБОТА</small><h1>Подарки со своим характером</h1><p>Загляните в мастерские, выберите изделие и обсудите детали с автором.</p><a href="https://market.pushok.shop/">Открыть каталог →</a></article><img src="https://market.pushok.shop/art3.webp" alt="Кружка и свеча с ягодным декором"></main>
<section><a href="https://market.pushok.shop/#profile"><h2>Мои покупки ↗</h2>Заказы, избранное и переписка</a><a href="https://studio.pushok.shop/"><h2>Мастерская ↗</h2>Оформить витрину и добавить первые работы</a><a href="https://market.pushok.shop/#feed"><h2>Сообщество ↗</h2>Познакомиться с мастерами и их работами</a></section>
<footer>Идёт тестирование. Витрины наполняются, онлайн-оплата отключена.<a href="https://market.pushok.shop/#profile">Войти в профиль →</a></footer></body></html>"""
def guard(ok,why):
    if not ok: raise RuntimeError(why)
def edit(s):
    if 'production.bridge350(' in s and "result['bridge350']" in s:return s
    gate='                if path == "/api/channel":'
    state='                    result = state(db, uid)'
    guard(s.count(gate)==s.count(state)==1 and 'production.bridge350(' not in s,'Unexpected API version')
    s=s.replace(gate,'''                if post and path in ("/api/approve350","/api/redeem350"):
                    result,token=production.bridge350(db,uid,old,path,data,self.headers,now,TTL,require)
                elif path == "/api/channel":''').replace(state,state+"\n                    result['bridge350']=self.headers.get('Host') in ('studio.pushok.shop','market.pushok.shop')")
    s=s.replace('f"SameSite=Lax; Max-Age=', 'f"SameSite=Lax; Secure; Max-Age=')
    compile(s,'api.py','exec')
    return s
def put(f,b):
    st=f.stat()
    with tempfile.NamedTemporaryFile(dir=f.parent,delete=False) as t:
        t.write(b)
        t.flush()
        os.fchown(t.fileno(),st.st_uid,st.st_gid)
        os.fchmod(t.fileno(),st.st_mode&0o777)
        os.fsync(t.fileno())
    os.replace(t.name,f)
def check():
    for sub in ('market','studio','','admin','analytics','postiz'):
        host=(sub+'.' if sub else '')+'pushok.shop'
        app=sub in ('market','studio')
        url='https://'+host+('/api/state' if app else '/')
        data,status=sp.check_output(['curl','-qsS','--noproxy','*','--max-time','8','--resolve',host+':443:127.0.0.1','-w','\n%{http_code}',url]).rsplit(b'\n',1)
        guard(status==(b'200' if app or not sub else b'401'),host+' '+status.decode())
        if app:
            d=json.loads(data)
            guard(d.get('bridge350') and d['studioBuild']==350 and not d['user'],host)
        if not sub:guard(data==HTML.encode(),host)
def restart():
    sp.run(['systemctl','restart','pushok-stage'],check=True,timeout=60)
def main():
    os.umask(0o077)
    guard(os.geteuid()==0 and socket.gethostname().split('.')[0]=='vm183730' and b' 48.102.12.59/' in sp.check_output(['ip','-4','-o','addr']),'Wrong VPS')
    base=Path('/opt/pushok-infra')
    api=Path('/opt/pushok-stage/api.py')
    home=Path('/srv/pushok-home300/index.html')
    guard(all(f.resolve()==f and f.stat().st_uid==0 for f in (base,api,home)),'Check ownership')
    guard((base/'build').read_text().strip()=='350' and 'def bridge350(' in api.with_name('production.py').read_text(),'Expected STUDIO350')
    old={f:f.read_bytes() for f in (home,api)}
    guard(hashlib.sha256(old[home]).hexdigest()=='adb632a397fadaa3e134fb940e5da07a9ba8a3dc16c204e02150440bfb5fd4fe' or old[home]==HTML.encode(),'Homepage changed')
    new={api:edit(old[api].decode()).encode(),home:HTML.encode()}
    if new!=old:
        backup=Path(tempfile.mkdtemp(dir=base,prefix='before-home350-'))
        print('Local rollback',backup)
        for f in old:shutil.copy2(f,backup/f.name)
        try:
            for f in new:
                guard(f.read_bytes()==old[f],'Concurrent update')
                put(f,new[f])
            restart()
            for i in range(12):
                try:check();break
                except Exception:
                    if i==11:raise
                    time.sleep(2)
        except BaseException:
            for f in old:
                if f.read_bytes()==new[f]:put(f,old[f])
            restart()
            raise
    else:check()
    print('HOME350 + LOGIN READY')
if __name__=='__main__':main()
