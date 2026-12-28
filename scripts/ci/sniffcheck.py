import base64, json, os, pathlib, secrets, socket, struct, subprocess, tempfile, time
host='127.0.0.1'
def bound(proto=socket.SOCK_STREAM):
 s=socket.socket(type=proto)
 s.bind((host,0))
 s.settimeout(2)
 return s
def port(s):return s.getsockname()[1]
def addr(n):return b'\x01'+socket.inet_aton(host)+struct.pack('!H',n)
def expect(s,n):
 data=b''
 while len(data)<n:
  more=s.recv(n-len(data))
  assert more
  data+=more
 return data
password=secrets.token_hex(16)
def login(pw):
 s=socket.create_connection((host,proxy),2)
 s.sendall(b'\x05\x01\x02')
 assert expect(s,2)==b'\x05\x02'
 s.sendall(b'\x01\x03usr'+bytes([len(pw)])+pw.encode())
 assert expect(s,2)==(b'\x01\x00' if pw==password else b'\x01\x01')
 return s
def silent(s):
 s.settimeout(.22)
 try:s.recv(4096)
 except socket.timeout:return
 raise AssertionError('unexpected forwarded packet')
import http.client,select
with tempfile.TemporaryDirectory() as d,bound() as target,socket.socket() as alternate:
 target.listen()
 alternate.bind(('127.0.0.2',port(target)))
 alternate.listen()
 with bound() as a,bound() as b,bound() as h:
  proxy=port(a);api=port(b)
  http_port=port(h) if os.getenv('SPLIT_LOCAL') else proxy
 secret=secrets.token_hex(16)
 policy={'listener':'auth','default':dict(socks='route',http='replace'),'branches':{'other':dict(socks='replace',http='route')}}
 cfg=dict(listeners=[dict(name='auth',type='mixed',listen=host,port=proxy,udp=False,users=[dict(username='usr',password=password)],**{'auth-associate':True})],rules=['XRAY-SCOPE,choice,REJECT','DOMAIN,local.test,DIRECT','MATCH,REJECT'],hosts={'local.test':'127.0.0.2'},sniffer={'enable':True,'sniff':{'TLS':{'ports':[443]}},'xray-local':policy})
 cfg.update({'external-controller':f'{host}:{api}','secret':secret,'required-capabilities':[dict(id='mihomet.local.xray-sniff',revision=1)],'proxies':[dict(name='other',type='direct')],'proxy-groups':[dict(name='choice',type='select',proxies=['DIRECT','other'])],'sub-rules':{'other':['DOMAIN,local.test,DIRECT','MATCH,REJECT','MATCH,other']}})
 if http_port!=proxy:
  cfg['listeners'][0]['auth-http-port']=http_port
  cfg['required-capabilities'].extend(dict(id='mihomet.local.'+name,revision=1) for name in ['auth-associate','split-ports'])
 f=pathlib.Path(d)/'config.yaml'
 binary=os.environ.get('AUTH_CORE','interop-mihomo/route-core')
 for bad in [dict(listener='missing'),dict(branches={}),dict(default=dict(http='replace',socks='invalid')),dict(branches={'unknown':policy['default']})]:
  invalid=json.loads(json.dumps(cfg))
  invalid['sniffer']['xray-local'].update(bad)
  f.write_text(json.dumps(invalid))
  result=subprocess.run([binary,'-t','-d',d,'-f',str(f)],capture_output=True,timeout=4)
  assert result.returncode!=0 and b'invalid Xray local sniffer policy' in result.stdout+result.stderr
 f.write_text(json.dumps(cfg))
 core=subprocess.Popen([os.environ.get('AUTH_CORE','interop-mihomo/route-core'),'-d',d,'-f',str(f)],stdout=subprocess.PIPE,stderr=subprocess.STDOUT)
 try:
  for i in range(80):
   if core.poll()!=None:raise RuntimeError(core.stdout.read()[-450:])
   try:socket.create_connection((host,api),2).close();break
   except OSError:time.sleep(.05)
  for choice in ['DIRECT','other','DIRECT']:
   apiConn=http.client.HTTPConnection(host,api,timeout=2)
   apiConn.request('PUT','/proxies/choice',json.dumps({'name':choice}),headers={'Authorization':'Bearer '+secret})
   assert apiConn.getresponse().status==204
   apiConn.close()
   for socks in (True,False):
    with (login(password) if socks else socket.create_connection((host,http_port),2)) as s:
     if socks:
      s.sendall(b'\x05\x01\x00'+addr(port(target)))
      assert expect(s,10)[1]==0
     else:
      hdr=base64.b64encode(('usr:'+password).encode()).decode()
      dest=f'{host}:{port(target)}'
      s.sendall(f'CONNECT {dest} HTTP/1.1\r\nHost: {dest}\r\nProxy-Authorization: Basic {hdr}\r\n\r\n'.encode())
      assert s.recv(4096).split()[1]==b'200'
     data=b'GET / HTTP/1.1\r\nHost: local.test\r\n\r\n'
     s.sendall(data)
     expected=target if socks==(choice=='DIRECT') else alternate
     ready=select.select([target,alternate],[],[],2)[0]
     assert ready==[expected],(choice,socks,[a.getsockname() for a in ready])
     with expected.accept()[0] as c:
      c.settimeout(2)
      assert expect(c,len(data))==data
     print(choice,'SOCKS' if socks else 'HTTP',expected.getsockname()[0],flush=True)
 finally:
  core.terminate();core.wait(timeout=4)
