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
with tempfile.TemporaryDirectory() as d,bound() as target,bound(socket.SOCK_DGRAM) as echo,bound(socket.SOCK_DGRAM) as client,bound(socket.SOCK_DGRAM) as other:
 target.listen()
 with bound() as reserved,bound() as second:
  proxy=port(reserved)
  http=port(second) if os.getenv('SPLIT_LOCAL') else proxy
 cfg=dict(listeners=[dict(name='auth',type='mixed',listen=host,port=proxy,udp=False,users=[dict(username='usr',password=password)],**{'auth-associate':True})],rules=['MATCH,DIRECT'])
 if http!=proxy:
  cfg['listeners'][0]['auth-http-port']=http
  cfg['required-capabilities']=[dict(id='mihomet.local.'+name,revision=1) for name in ['auth-associate','split-ports']]
 f=pathlib.Path(d)/'config.yaml'
 f.write_text(json.dumps(cfg))
 core=subprocess.Popen([os.environ.get('AUTH_CORE','interop-mihomo/route-core'),'-d',d,'-f',str(f)],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
 try:
  for i in range(80):
   assert core.poll() is None
   try:s=socket.create_connection((host,proxy),2);break
   except OSError:time.sleep(.05)
  else:raise AssertionError('listener absent')
  with s:
   s.sendall(b'\x05\x01\x00')
   assert expect(s,2)==b'\x05\xff'
  login('wrong').close()
  if http!=proxy:
   for n,msg in [(proxy,b'GET http://localhost/ HTTP/1.1\r\nHost: localhost\r\n\r\n'),(http,b'\x05\x01\x02'),(http,b'\x04\x01')]:
    with socket.create_connection((host,n),2) as sock:
     sock.sendall(msg)
     try:assert sock.recv(32)==b''
     except ConnectionResetError:pass
   print('Cross-protocol isolation PASS')
  for pw in ['', 'wrong', password]:
   with socket.create_connection((host,http),2) as s:
    hdr='Proxy-Authorization: Basic '+base64.b64encode(('usr:'+pw).encode()).decode()+'\r\n' if pw else ''
    dest=f'{host}:{port(target)}'
    s.sendall(f'CONNECT {dest} HTTP/1.1\r\nHost: {dest}\r\n{hdr}\r\n'.encode())
    status=s.recv(4096).split()[1]
    if pw==password:
     assert status==b'200'
     s.sendall(b'http')
     with target.accept()[0] as c:assert expect(c,4)==b'http'
    else:assert status in [b'403',b'407']
  with socket.create_connection((host,http),2) as s:
   s.sendall(f'GET http://{dest}/check HTTP/1.1\r\nHost: {dest}\r\n{hdr}Connection: close\r\n\r\n'.encode())
   with target.accept()[0] as c:
    c.settimeout(2)
    raw=b''
    while b'\r\n\r\n' not in raw:
     raw+=expect(c,1)
    assert raw.startswith(b'GET /check ') and b'proxy-authorization' not in raw.lower()
    c.sendall(b'HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n')
   assert s.recv(4096).split()[1]==b'204'
  with login(password) as s:
   s.sendall(b'\x05\x01\x00'+addr(port(target)))
   assert expect(s,10)[1]==0
   s.sendall(b'socks')
   with target.accept()[0] as c:assert expect(c,5)==b'socks'
  print('HTTP CONNECT and SOCKS5 authentication PASS')
  msg=bytes(3)+addr(port(echo))+b'probe'
  other.sendto(msg,(host,proxy));silent(echo)
  with login(password) as s:
   s.sendall(b'\x05\x03\x00'+addr(0))
   assert expect(s,10)[1]!=0
  with login(password) as s:
   s.sendall(b'\x05\x03\x00'+addr(port(client)))
   answer=expect(s,10)
   assert answer[:8]==b'\x05\x00\x00\x01'+socket.inet_aton(host)
   relay=(host,int.from_bytes(answer[-2:],'big'))
   other.sendto(msg,relay);silent(echo)
   client.sendto(msg,relay)
   echo.settimeout(2)
   data,peer=echo.recvfrom(1024)
   assert data==b'probe'
   echo.sendto(data,peer)
   assert client.recv(1024)==msg
  time.sleep(.15)
  client.sendto(msg,relay);silent(echo)
  print('UDP source pinning, round trip and teardown PASS')
 finally:
  core.terminate();core.wait(timeout=5)
