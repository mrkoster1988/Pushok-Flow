import install as i,tempfile
from pathlib import Path
assert i.digest(Path('boot.js').read_bytes())==i.BOOT
s="""def deploy():
 sp.run(['openssl','pkeyutl','-verify'],check=True)
 data=json.loads(payload)
 if data.get('channel')=='owner-api-v1':
  return
"""
assert i.route(i.route(s))==i.route(s)
with tempfile.TemporaryDirectory() as d:
 i.ROOT=Path(d);i.safe=lambda p:True
 p=i.ROOT/'boot2.js';old=Path('boot.js').read_bytes();p.write_bytes(old)
 i.public=lambda:p.read_bytes()
 i.apply('check');i.apply('enable');assert p.read_bytes()==old+i.ADD
 i.apply('disable');assert p.read_bytes()==old
 i.public=lambda:old
 try:i.apply('enable')
 except RuntimeError:pass
 else:raise AssertionError
 assert p.read_bytes()==old
 print('check, enable, disable, rollback OK')
