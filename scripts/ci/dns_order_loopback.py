import json, socket, struct, tempfile, subprocess, pathlib, threading, time

def udp():
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.bind(("127.0.0.1",0))
    return sock

def endpoint(sock):
    return "127.0.0.1:%s" % sock.getsockname()[1]

def answer(sock,label):
    while True:
        packet,client = sock.recvfrom(4096)
        end = packet.index(b'\0',12)+5
        calls.append(label)
        if label=="B" and packet[13:17]==b"slow":
            times.append(time.monotonic())
            continue
        if label=="D" and packet[13:17]==b"slow":
            times.append(time.monotonic())
        record = b'\xc0\x0c'+struct.pack('!HHIH',1,1,60,4)+socket.inet_aton('192.0.2.13') if label=='C' else b''
        sock.sendto(packet[:2]+struct.pack('!HHHHH',0x8180,1,int(bool(record)),0,0)+packet[12:end]+record,client)

calls=[]
times=[]
a,b,c,other,listener = [udp() for _ in range(5)]
for sock,label in zip((a,b,c,other),"ABCD"):
    threading.Thread(target=answer,args=(sock,label),daemon=True).start()
uri=lambda s:'udp://'+endpoint(s)+'#DIRECT'
config={'dns':{'enable':True,'listen':endpoint(listener),'enhanced-mode':'redir-host','nameserver':[uri(b),uri(other)],'xray-default-index':1,
               'nameserver-policy':{'rule-set:first':uri(a),'rule-set:last':uri(c)}},
        'rule-providers':{key:{'type':'inline','behavior':'classical','payload':['DOMAIN,'+name+'.test']} for key,name in [('first','first'),('last','last')]},
        'rules':['MATCH,DIRECT']}
port=listener.getsockname()
listener.close()
for restricted in (False, True):
    if restricted:
        config['dns']['xray-timeout-ms']=[0,125,0,0]
        config['dns']['xray-skip-fallback']=[True,False,False,True]
    with tempfile.TemporaryDirectory() as d:
        pathlib.Path(d,'config.yaml').write_text(json.dumps(config))
        core=subprocess.Popen(['interop-mihomo/route-core','-d',d])
        try:
            with udp() as client:
                client.settimeout(1)
                cases=[('last','C'),('first','ABD' if restricted else 'ABDC'),('none','BD' if restricted else 'ABDC')]
                if restricted: cases.append(('slow','BD'))
                for name,want in cases:
                    calls.clear()
                    packet=struct.pack('!HHHHHHB',100,256,1,0,0,0,len(name))+name.encode()+b'\x04test\0\0\x01\0\x01'
                    for _ in range(5):
                        assert core.poll() is None
                        client.sendto(packet,port)
                        try:
                            data=client.recv(4096)
                            break
                        except socket.timeout: pass
                    else: raise AssertionError('no DNS response')
                    print(name,calls)
                    if name=='slow':
                        print('Silent resolver fallback delay:',times[1]-times[0])
                        assert 0.09 <= times[1]-times[0] < 0.9
                    assert ''.join(calls)==want and (socket.inet_aton('192.0.2.13') in data) == ('C' in want)
        finally:
            core.terminate()
            core.wait(timeout=5)
