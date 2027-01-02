"""One-time addition of one static HTML destination to the existing signed release tool."""
import os, socket, subprocess as sp, tempfile, fcntl, shutil, hashlib, stat
from pathlib import Path
BASE=Path('/opt/pushok-infra')
HOME=Path('/srv/pushok-home300/index.html')
def require(test):
    if not test: raise RuntimeError('Unexpected host, version, or file state')
def patch(s):
    def edit(a,b):
        nonlocal s
        require(s.count(a)==1)
        s=s.replace(a,b)
    edit('def check(ok):',"""HOME500=P('/srv/pushok-home300/index.html')
ALLOWED.add('homepage.html')
def check(ok):""")
    edit('  f=ROOT/name\n  check(digest',"""  f=HOME500 if name=='homepage.html' else ROOT/name
  check(digest""")
    edit("  dest=backup/f.relative_to('/opt');","  dest=backup/('homepage.html' if f==HOME500 else f.relative_to('/opt'));")
    edit("  service('pushok-stage')\n  if agent:service('pushok-agent')\n  def fetch", """  if set(files)!={HOME500}:service('pushok-stage')
  if agent:service('pushok-agent')
  def fetch""")
    edit("  write(B/'build',str(seq).encode(),0o600)", """  if HOME500 in files:
   check(home500()==HOME500.read_bytes())
  write(B/'build',str(seq).encode(),0o600)""")
    edit("  service('pushok-stage');raise", """  if set(files)!={HOME500}:service('pushok-stage')
  raise""")
    edit('def deploy(blob):',"""def home500():
 return sp.check_output(['curl','-qfsS','--noproxy','*','--max-time','10','--resolve','pushok.shop:443:127.0.0.1','https://pushok.shop/'])
def deploy(blob):""")
    compile(s,'direct11.py','exec')
    return s
def install():
    os.umask(0o077)
    require(os.getuid()==0 and socket.gethostname().split('.')[0]=='vm183730' and ' 48.102.12.59/' in sp.check_output(['ip','-4','-o','addr'],text=True))
    tool=BASE/'direct11.py'
    for f in (BASE,tool,HOME.parent,HOME):
        require(f.resolve()==f and f.stat().st_uid==0 and f.stat().st_mode&0o022==0)
    with open(BASE/'direct.lock','a') as lock:
        fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        require(int((BASE/'build').read_text())>=500)
        old=tool.read_bytes()
        if b'HOME500=P(' in old:
            print('Already configured');return
        require(hashlib.sha256(old).hexdigest()=='7881b875e26c119852f99e7f636dfb58b1b9ec55d5c98bbd7dbbc81d1a316a20')
        new=patch(old.decode()).encode()
        require(sp.check_output(['curl','-qfsS','--noproxy','*','--max-time','10','--resolve','pushok.shop:443:127.0.0.1','https://pushok.shop/'])==HOME.read_bytes())
        backup=Path(tempfile.mkdtemp(dir=BASE,prefix='before-delivery500-'))
        shutil.copy2(tool,backup/tool.name)
        print('Local rollback',backup)
        with tempfile.NamedTemporaryFile(dir=BASE,delete=False) as t:
            t.write(new);t.flush();os.fsync(t.fileno());os.fchmod(t.fileno(),stat.S_IMODE(tool.stat().st_mode))
        require(tool.read_bytes()==old)
        os.replace(t.name,tool)
        print('HOME DELIVERY 500 READY')
if __name__=='__main__':install()
