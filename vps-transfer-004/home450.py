"""Home 450. No service restart or other site changes."""
import os,socket,subprocess as sp,hashlib,tempfile,shutil
from pathlib import Path
HTML = '<!doctype html><html lang="ru"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><meta name="robots" content="noindex"><title>Пушок — мастерские ручной работы</title>\n<style>\n*{box-sizing:border-box}body{max-width:1260px;padding:0 4vw;margin:auto;background:#fcfaf4;color:#163f37;font:16px/1.5 system-ui}a{text-decoration:none;color:inherit}a:focus-visible{outline:3px solid #c96036;outline-offset:3px}a:hover{text-decoration:underline}header,nav,footer,.line{display:flex;align-items:center;justify-content:space-between;gap:22px}header{padding:22px 0}.logo{font:600 34px Georgia;letter-spacing:-1px}.logo i{color:#bd5a40;font-style:normal}.pill,.cta{border-radius:50px;padding:11px 20px;display:inline-block;background:#174437;color:#fff;font-weight:600}.hero{border-radius:34px;background:#133e34;color:#fff9ed;display:grid;grid-template-columns:1fr 1fr;overflow:hidden}.copy{padding:clamp(28px,5vw,68px);align-self:center}small{font-size:11px;letter-spacing:2px;font-weight:700;color:#ffdcad}h1,h2,h3{font:normal clamp(40px,5.6vw,78px)/1.02 Georgia;letter-spacing:-.04em;margin:16px 0}p{max-width:35ch;margin:12px 0 24px}.cta{color:#19392f;background:#ffe0b9;padding:15px 25px}.hero img{width:100%;height:100%;object-fit:cover;min-height:0}.line{margin:28px 0 18px}.line a{white-space:nowrap}h2{font-size:clamp(28px,3vw,42px);margin:0}.cards{display:grid;gap:16px;grid-template-columns:repeat(3,1fr)}.cards a{overflow:hidden;border-radius:22px;background:#eee3cf;padding:0 0 20px}.cards a:nth-child(2){background:#e2ece2}.cards a:last-child{background:#f9e3da}.cards img{width:100%;height:clamp(125px,17vw,235px);object-fit:cover}.cards span{display:block;padding:0 20px}h3{margin:12px 20px;font-size:26px;letter-spacing:-.02em}footer{margin:28px 0 36px;font-size:14px}footer a{white-space:nowrap}\n@media(max-width:740px){header{padding:14px 0;gap:6px}.logo{font-size:25px}nav{gap:12px;font-size:14px}.pill{padding:9px 13px}.hero,.cards{grid-template-columns:1fr}.hero{border-radius:24px}.hero img{grid-row:1;height:clamp(164px,50vw,260px)}.copy{padding:21px 23px 24px}h1{font-size:clamp(34px,9vw,45px);margin:10px 0}p{margin:8px 0 16px}.line,footer{align-items:flex-start;flex-direction:column;gap:8px}.cards{gap:12px}.cards a{display:grid;grid-template-columns:31% 1fr;grid-template-rows:auto 1fr;padding:0;font-size:14px}.cards img{grid-row:1/3;height:100%;min-height:118px}.cards h3{margin:16px 13px 6px;font-size:21px}.cards span{padding:0 13px 14px}.line{margin:22px 0 12px}.line a{font-size:14px}}\n</style></head>\n<body><header><a class="logo" href="/"><i>✽</i> Пушок</a><nav><a href="https://studio.pushok.shop/">Мастерам</a><a class="pill" href="https://market.pushok.shop/#profile">Профиль</a></nav></header>\n<main><div class="hero"><div class="copy"><small>МАСТЕРСКИЕ РУЧНОЙ РАБОТЫ</small><h1>Подарок, в котором узнают себя</h1><p>Выберите работу и напишите мастеру. Обсудите цвет, размер и дату, к которой нужен подарок.</p><a class="cta" href="https://market.pushok.shop/">Смотреть каталог →</a></div><img src="https://market.pushok.shop/art3.webp" alt="Кружка и свеча с ягодным декором в подарочной коробке"></div>\n<div class="line"><h2>С чего начать</h2><a href="https://market.pushok.shop/#feed">Сообщество мастеров ↗</a></div>\n<div class="cards"><a href="https://market.pushok.shop/#gifts"><img src="https://market.pushok.shop/art18.webp" alt=""><h3>Подобрать подарок</h3><span>Укажите повод, интересы и бюджет</span></a><a href="https://market.pushok.shop/#favorites"><img src="https://market.pushok.shop/art16.webp" alt=""><h3>Моё избранное</h3><span>Вернитесь к работам, которые отметили сердечком</span></a><a href="https://studio.pushok.shop/#register/1"><img src="https://market.pushok.shop/art1.webp" alt=""><h3>Открыть мастерскую</h3><span>Оформите витрину и добавьте первую работу</span></a></div></main>\n<footer>Площадка в тестовом режиме. Витрины наполняются, онлайн-оплата отключена.<a href="https://market.pushok.shop/#basket">Корзина →</a></footer></body></html>\n'
def guard(ok,why):
    if not ok: raise RuntimeError(why)
def put(f,b):
    st=f.stat()
    with tempfile.NamedTemporaryFile(dir=f.parent,delete=False) as t:
        t.write(b)
        t.flush()
        os.fchown(t.fileno(),st.st_uid,st.st_gid)
        os.fchmod(t.fileno(),st.st_mode&0o777)
        os.fsync(t.fileno())
    os.replace(t.name,f)

def main():
    os.umask(0o077)
    guard(os.geteuid()==0 and socket.gethostname().split('.')[0]=='vm183730' and b' 48.102.12.59/' in sp.check_output(['ip','-4','-o','addr']),'Wrong VPS')
    f=Path('/srv/pushok-home300/index.html')
    base=Path('/opt/pushok-infra')
    guard(all(p.resolve()==p and p.stat().st_uid==0 for p in (f,base,f.parent)),'Ownership')
    guard(int((base/'build').read_text())>=450,'Expected STUDIO450')
    old=f.read_bytes()
    new=HTML.encode()
    guard(hashlib.sha256(old).hexdigest()=="b5247f129e206181af80735289a8e1d43bc45c55d36319a523ad9f717074fbe6" or old==new,'Homepage has changed')
    if old!=new:
        backup=Path(tempfile.mkdtemp(dir=base,prefix="before-home450-"))
        shutil.copy2(f,backup/f.name)
        print('Local rollback',backup)
        guard(f.read_bytes()==old,'Concurrent update')
        put(f,new)
    try:
        page=sp.check_output(['curl','-qfsS','--noproxy','*','--max-time','12','--resolve','pushok.shop:443:127.0.0.1','https://pushok.shop/'])
        guard(page==new,'Homepage verification failed')
    except BaseException:
        if f.read_bytes()==new and old!=new:put(f,old)
        raise
    print('HOME450 READY')
if __name__=='__main__':main()
