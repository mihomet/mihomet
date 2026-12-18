"""Pure receipt assertions, shared by CLI readback and negative controls."""
import re

CORE = '60a55a595be03e87b13d78a4be52c0d83fae779d61ced8ebd09e20503825131d'
LABELS = ['all', 'blacklist-empty', 'whitelist-helper-self', 'whitelist-self', 'whitelist-stale', 'whitelist-empty', 'blacklist-helper']


def vpn_uid_ranges(rules):
    """Bind unmarked capture rules to the explicit TUN table, independent of priority."""
    captured = [tuple(map(int, row)) for row in re.findall(
        r'^\d+:\s+from all fwmark 0x0/0x20000 iif lo uidrange (\d+)-(\d+) lookup (\d+)\s*$', rules, re.M)]
    explicit = re.findall(
        r'^\d+:\s+from all(?: iif lo)? oif (tun\d+) uidrange (\d+)-(\d+) lookup (\d+)\s*$', rules, re.M)
    assert captured and explicit
    assert len({row[0] for row in explicit}) == 1
    explicit_ranges = [tuple(map(int, row[1:])) for row in explicit]
    assert len({row[2] for row in captured + explicit_ranges}) == 1
    assert sorted(captured) == sorted(explicit_ranges)
    assert all(lo <= hi for lo, hi, _ in captured)
    return [(lo, hi) for lo, hi, _ in captured]


def verify_body(run, app, rows, teardown, snapshots):
    assert run['passed'] and run['normalTeardown'] and run['emulatorReaped']
    assert run['emulatorExitCode'] == run['shutdownCommandExitCode'] == run['routingImmediateCaptureExitCode'] == 0
    assert not run.get('captureErrors')
    gate = run['memoryGate']
    assert gate['passed'] and gate['sampledThroughTeardown'] and gate['samples'] > 0
    assert max(gate['maxRssKiB'], gate['maxPssKiB']) <= 3*1024**2
    events = dict(line.split() for line in run['cgroup']['memoryEvents'].splitlines())
    assert int(events['oom']) == int(events['oom_kill']) == 0
    assert run['cgroup']['memoryMax'] == '3221225472' and run['cgroup']['swapMax'] == '0'
    assert len(run['cpuAffinity']) == 2 and run['guestMemTotalKiB'] <= 1536*1024
    assert run['api'] == app['api'] and app['result'] == app['routingMatrixResult'] == 'PASS'
    assert app['appUid'] != app['helperUid'] and min(app['appUid'], app['helperUid']) >= 10000
    assert app['installedCoreSha256'] == CORE and app['installedCoreBytes'] == 69268384
    payloads = [row for row in rows if row['event'] == 'payload']
    requests = {q['nonce']: q for q in app['requests']}
    assert len(requests) == len(app['requests'])
    checked = []

    def check(nonce, success, route=None):
        q = requests[nonce]
        assert q['actor'] in ['app', 'helper']
        assert (q['success'] if q['actor'] == 'app' else q['status'] == 200) == success, nonce
        if q['actor'] == 'helper':
            assert q['socketCreated'] and q['attempted'], nonce
            assert q['failureKind'] in ([''] if success else ['network_eof', 'network_io']), nonce
            assert not q['error'] if success else bool(q['error']), nonce
            if not success: assert q['status'] == -1 and q['body'] == '', nonce
            if success: assert q['proofReplies'] >= 1, nonce
        assert q['uid'] == app['appUid' if q['actor'] == 'app' else 'helperUid']
        hits = [row for row in payloads if row['nonce'] == nonce]
        assert bool(hits) == success, nonce
        if success:
            assert q['body'] == 'vpn-proof:' + nonce
            assert all(row['route'] == route and row['protocol'] == q['protocol'] and row['destination'] == q['destination'] for row in hits), nonce
        checked.append(nonce)

    for proto in ['tcp', 'udp']:
        for prefix, success, route in [('before-app-', True, 'direct'), ('before-helper-', True, 'direct'),
                ('dead-app-', False, None), ('dead-helper-', False, None), ('before-testnet-', False, None)]:
            check(prefix+proto, success, route)
    assert [b['label'] for b in app['branches']] == LABELS
    for b in app['branches']:
        label = b['label']
        assert b['childUid'] == app['appUid'] and b['afterStopTunFds'] == 0 and b['childReaped']
        assert re.search(r'(?m)^Uid:\s+' + str(app['appUid']) + r'\s', b['childStatus'])
        packages = set(b['selectedPackages'])
        allowed = packages - {'org.mihomet.app'}
        captured = (b['mode'] == 'ALL' or b['mode'] == 'BLACKLIST' and 'org.mihomet.coreintegration.probe' not in packages
            or b['mode'] == 'WHITELIST' and (not allowed or 'org.mihomet.coreintegration.probe' in allowed))
        assert captured == b['expectedHelperCaptured']
        for proto in ['tcp', 'udp']:
            for suffix, success, route in [('-app-', True, 'direct'), ('-host-', not captured, 'direct'),
                    ('-native-', captured, 'socks'), ('-after-app-', True, 'direct'),
                    ('-after-host-', True, 'direct'), ('-after-native-', False, None)]:
                check(label+suffix+proto, success, route)
        snap = snapshots[label]
        ranges = vpn_uid_ranges(snap['rules'])
        assert ranges and not any(lo <= app['appUid'] <= hi for lo, hi in ranges), label
        assert any(lo <= app['helperUid'] <= hi for lo, hi in ranges) == captured, label
        assert all(text in snap['connectivity'] for text in ['tun0', '0.0.0.0/0', '::/0'])
        assert all(text in snap['runtime'] for text in ['10.0.2.2/32,REJECT', '203.0.113.42/32,PROXY'])
        if captured:
            for proto in ['TCP', 'UDP']:
                assert re.search(r'\['+proto+r'\].*--> 10\.0\.2\.2:.*using REJECT', snap['core']), label
                assert re.search(r'\['+proto+r'\].*--> 203\.0\.113\.42:19808.*using PROXY\[host-native\]', snap['core']), label
    stable = app['branches'][0]
    assert len(stable['stableFlowObservations']) == 16 and all(s['upstream'] for s in stable['stableFlowObservations'])
    assert stable['stableConnectionId']
    # The raw controller string records every observed ID; no mock flow substitutes.
    assert all(stable['stableConnectionId'] in s['connections'] for s in stable['stableFlowObservations'])
    stream = [row for row in payloads if row['nonce'] == 'stable-stream']
    assert len(stream) == 24 and all(row['route'] == 'socks' and row['protocol'] == 'tcp' for row in stream)
    assert len({(row['connection'], tuple(row['peer'])) for row in stream}) == 1
    check('stable-stream', True, 'socks')
    assert requests['stable-stream']['proofReplies'] == 24
    assert any(e['event'] == 'available' for e in app['networkEvents'])
    assert teardown['closed'] and teardown['clientsRemaining'] == teardown['threadsRemaining'] == 0
    interruption = None
    if 'interruptionEvents' in stable:
        check('interrupt-ready', True, 'direct')
        lost = [e for e in stable['interruptionEvents'] if e['event'] == 'lost']
        available = [e for e in stable['interruptionEvents'] if e['event'] == 'available']
        assert lost and available and min(e['atMs'] for e in lost) < max(e['atMs'] for e in available)
        assert len(stable['interruptionTraffic']) == 16
        old_wifi = {n['network'] for observation in stable['stableFlowObservations'] for n in observation['upstream']
                    if re.search(r'Transports: WIFI(?: |$)', n['capabilities'])}
        lost_wifi = [e for e in lost if e['network'] in old_wifi]
        assert lost_wifi
        recovered_wifi = [e for e in stable['interruptionEvents'] if e['event'] == 'capabilities'
                          and e['network'] not in old_wifi and re.search(r'Transports: WIFI(?: |$)', e['caps'])]
        assert any(a['network'] == caps['network'] and a['atMs'] >= lost_wifi[0]['atMs']
                   and caps['atMs'] >= a['atMs'] for a in available for caps in recovered_wifi)
        for observation in stable['interruptionTraffic']:
            q = requests[observation['nonce']]
            assert q == observation
            success = q.get('success', q.get('status') == 200)
            check(q['nonce'], success, 'direct' if q['actor'] == 'app' else 'socks')
        for proto in ['tcp', 'udp']:
            check('recovered-app-'+proto, True, 'direct')
            check('recovered-native-'+proto, True, 'socks')
        interruption = {'lostCallbacks': len(lost), 'availableCallbacks': len(available)}
    else:
        assert 'no interruption/handoff qualification' in stable['interruptionGap']
    cancellation = app.get('cancelAdmission')
    if cancellation:
        assert cancellation['imageFdsAfter'] == cancellation['tunFdsAfter'] == 0
        assert cancellation['childrenAfter'] == [] and cancellation['noResurrection']
    return {'api': run['api'], 'checkedNonces': len(checked), 'stableHostReceipts': len(stream),
        'cancellation': bool(cancellation), 'interruptionGap': stable.get('interruptionGap'), 'interruption': interruption}
