"""Exercise the real shell's ownership, DNS and teardown logic with fake Android commands.

These tests do not prove kernel forwarding or OEM hotspot compatibility.
"""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import threading
import unittest

SCRIPT = Path(__file__).resolve().parents[1] / "service/src/main/assets/hotspot-sharing.sh"
MOCK = r'''#!/usr/bin/env python3
import json, os, pathlib, sys, time
p = pathlib.Path(os.environ['MOCK_STATE'])
s = json.loads(p.read_text())
name = pathlib.Path(sys.argv[0]).name
a = sys.argv[1:]
s['calls'].append([name] + a)
code = 0
out = ''
if name == 'id': out = os.environ.get('MOCK_UID', '0')
elif name == 'getprop': out = os.environ.get('MOCK_SDK', '35')
elif name == 'settings':
    if a[0] == 'get':
        out = s['offload']
        if os.environ.get('MOCK_FAIL_SETTINGS'): code = 1
    elif a[0] == 'put': s['offload'] = a[-1]
    elif a[0] == 'delete': s['offload'] = 'null'
elif name == 'dumpsys' and os.environ.get('MOCK_PROBE') and s.get('ticks')==1: code=1
elif name == 'dumpsys': out = '  wlan1 - TetheredState - lastError = 0'
elif name == 'sleep':
    if os.environ.get('MOCK_DROP_ROUTES') and s['routes'] and not s.get('lost'):
        s['lost'] = True
        s['routes'] = []
        s['rules'] = []
    s['ticks']=s.get('ticks',0)+1
    if s['ticks']==2 and os.environ.get('MOCK_PROBE'):
        s['protected'] = len(s['routes'])==2 and len(s['rules'])==2 and ['-i','wlan1','-j','DROP'] in s['entries']['iptables:filter:CMFA_HS_F']
    if s['ticks']==1 and os.environ.get('MOCK_ORDER'):
        s['entries']['iptables:filter:FORWARD'].insert(0,['-j','ACCEPT'])
    time.sleep(0.03)
elif name in ('iptables', 'ip6tables'):
    if a[:1] == ['-w']: a = a[2:]
    table = 'filter'
    if a[:1] == ['-t']: table, a = a[1], a[2:]
    entries = s.setdefault('entries', {})
    prefix = name + ':' + table + ':'
    op, chain = a[0], (a[1] if len(a)>1 else '')
    key = prefix + chain
    rows = entries.setdefault(key,[])
    if op == '-S':
        if not chain:
            out = '\n'.join('-N '+k.split(':')[-1] for k in s['chains'] if k.startswith(prefix))
        elif key in s['chains'] or chain in ('FORWARD','PREROUTING','POSTROUTING'):
            out = '\n'.join('-A '+chain+' '+' '.join(r) for r in rows)
        else: code=1
    elif op == '-N': s['chains'].append(key)
    elif op == '-F': rows.clear()
    elif op == '-X':
        if key in s['chains']: s['chains'].remove(key)
    elif op == '-C': code = int(a[2:] not in rows)
    elif op == '-D':
        if a[2:] in rows: rows.remove(a[2:])
        else: code=1
    elif op == '-I': rows.insert(int(a[2])-1, a[3:])
    elif op == '-A':
        if os.environ.get('MOCK_FAIL_DNS') and 'DNAT' in a: code = 1
        else: rows.append(a[2:])
elif name == 'ip':
    if a[:4] == ['-o', '-4', 'addr', 'show']:
        if 'dev' in a:
            addr = (p.parent / 'address').read_text()
            out = '8: wlan1    inet ' + addr + ' scope global wlan1'
        else:
            out = '9: tun9    inet 172.19.0.1/30 scope global tun9'
    elif a == ['-4', 'rule', 'show']:
        if os.environ.get('MOCK_PARTIAL') and len(s['rules'])==2 and not s.get('lost'):
            s['lost']=True
            s['rules'].pop()
        out = '\n'.join((' '.join(r) if r[0]!='priority' else r[1]+': from all '+' '.join(r[2:])) for r in s['rules'])
    elif a[:3] == ['-4', 'rule', 'add']: s['rules'].append(a[3:])
    elif a[:3] == ['-4', 'rule', 'del']:
        if a[3:] in s['rules']: s['rules'].remove(a[3:])
        else: code = 1
    elif a[:3] == ['-4', 'route', 'replace']: s['routes'].append(a[3:])
    elif a[:3] == ['-4', 'route', 'flush']:
        if os.environ.get('MOCK_CLEANUP') and s['routes']: code=1
        else: s['routes'] = []
    elif a[:3] == ['-4', 'route', 'show']: out = '\n'.join(' '.join(r) for r in s['routes'])
p.write_text(json.dumps(s))
if out: print(out)
sys.exit(code)
'''


class HotspotRootTest(unittest.TestCase):
    def run_session(self, extra_env=None, expected_exit=0, active=True, stale_boot=False,
                    next_address=None, existing_rules=None):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            state = root / 'state.json'
            existing_rules = existing_rules or []
            state.write_text(json.dumps(dict(calls=[], chains=[], rules=existing_rules, routes=[], offload='0')))
            address = root / 'address'
            address.write_text('192.168.43.1/24')
            binary = root / 'mock'
            binary.write_text(MOCK)
            binary.chmod(0o755)
            for name in ('ip', 'iptables', 'ip6tables', 'getprop', 'id', 'dumpsys', 'settings', 'sleep'):
                (root / name).symlink_to(binary)
            for name in ('lo', 'wlan1', 'tun9'):
                (root / 'net' / name).mkdir(parents=True)
            (root / 'boot-id').write_text('new-boot')
            if stale_boot:
                (root / 'hotspot-root.lock').mkdir()
                (root / 'hotspot-root.lock/boot').write_text('old-boot')
            script = root / 'run.sh'
            script.write_text(SCRIPT.read_text().replace('/sys/class/net/', str(root / 'net') + '/')
                              .replace('/proc/sys/kernel/random/boot_id', str(root / 'boot-id')))
            lease = root / 'active.lease'
            lease.touch()
            env = dict(os.environ, PATH=str(root) + ':' + os.environ['PATH'], MOCK_STATE=str(state))
            env.update(extra_env or {})
            proc = subprocess.Popen(['sh', str(script), str(os.getpid()), str(lease), ''],
                                    env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
            wait_for_repair = any(env.get(k) for k in ('MOCK_DROP_ROUTES','MOCK_PROBE','MOCK_ORDER'))
            output = []
            timeout = threading.Timer(75, proc.kill)
            timeout.start()
            try:
                for line in proc.stdout:
                    output.append(line)
                    if 'Rules installed' in line:
                        if wait_for_repair:
                            wait_for_repair = False
                        elif next_address:
                            address.write_text(next_address)
                            next_address = None
                        else:
                            lease.unlink()
                self.assertEqual(proc.wait(timeout=15), expected_exit, ''.join(output))
            finally:
                timeout.cancel()
                if proc.poll() is None:
                    proc.kill()
                proc.wait()
                proc.stdout.close()
            s = json.loads(state.read_text())
            self.assertEqual(any('Rules installed' in l for l in output), active, ''.join(output))
            s['output']=''.join(output)
            self.assertFalse(any('CMFA_HS_' in str(rows) for rows in s.get('entries',{}).values()))
            self.assertEqual(s['chains'], [])
            self.assertEqual(s['rules'], existing_rules)
            if not env.get('MOCK_CLEANUP'): self.assertEqual(s['routes'], [])
            self.assertEqual(s['offload'], '0')
            self.assertFalse((root / 'hotspot-root.lock').exists())
            return s

    def test_probe_loss_preserves_protection(self):
        self.assertTrue(self.run_session({'MOCK_PROBE':'1'})['protected'])

    def test_first_incomplete_install_is_repaired_before_ready(self):
        state = self.run_session({'MOCK_PARTIAL':'1'})
        self.assertLess(state['output'].index('REPAIR incomplete'), state['output'].index('READY'))

    def test_restore_hook_priority(self):
        state = self.run_session({'MOCK_ORDER':'1'})
        self.assertEqual(sum(c[-4:] == ['FORWARD','2','-j','CMFA_HS_F'] for c in state['calls']), 2)

    def test_cleanup_failure_reported(self):
        state = self.run_session({'MOCK_CLEANUP':'1'}, expected_exit=2)
        self.assertIn('CLEANUP_FAILED routes',state['output'])
        self.assertNotIn('rules cleaned',state['output'])
        self.assertEqual(len(state['routes']),2)

    def test_share_dns_ipv6_and_teardown(self):
        s = self.run_session(stale_boot=True)
        calls = [' '.join(c) for c in s['calls']]
        self.assertTrue(any('DNAT --to-destination 172.19.0.2:53' in c for c in calls))
        self.assertTrue(any('ip6tables -w 3 -A CMFA_HS_6 -i wlan1 -j DROP' in c for c in calls))
        self.assertTrue(any('priority 20663 iif wlan1 lookup 17963' in c for c in calls))

        adds = [c for c in calls if c.startswith('ip -4 rule add') and 'iif tun9' in c]
        self.assertEqual(adds, ['ip -4 rule add priority 20663 iif tun9 to 192.168.43.0/24 lookup 17963'])

    def test_subnet_change_on_same_interface(self):
        s = self.run_session(next_address='192.168.19.191/26')
        calls = [' '.join(c) for c in s['calls']]
        old = 'ip -4 rule del priority 20663 iif tun9 to 192.168.43.0/24 lookup 17963'
        new = 'ip -4 rule add priority 20663 iif tun9 to 192.168.19.128/26 lookup 17963'
        self.assertLess(calls.index(old), calls.index(new))
        self.assertIn('ip -4 route replace 192.168.19.128/26 dev wlan1 table 17963', calls)

    def test_repair_routes_on_unchanged_interface(self):
        state = self.run_session({'MOCK_DROP_ROUTES': '1'})
        self.assertTrue(state['lost'])
        for command in ('ip -4 route replace default', 'ip -4 rule add priority 20663 iif wlan1'):
            self.assertEqual(sum(' '.join(call).startswith(command) for call in state['calls']), 2)

    def test_existing_rule_protects_empty_reserved_table(self):
        s = self.run_session(expected_exit=1, active=False,
                             existing_rules=[['1000:', 'from', 'all', 'lookup', '17963']])
        self.assertFalse(any(c[:3] == ['ip', '-4', 'route'] and 'flush' in c for c in s['calls']))

    def test_offload_read_failure_releases_lock(self):
        self.run_session({'MOCK_FAIL_SETTINGS': '1'}, expected_exit=1, active=False)

    def test_android_10_priority(self):
        s = self.run_session({'MOCK_SDK': '29'})
        self.assertTrue(any('17663' in c for c in s['calls']))

    def test_root_denied_does_not_change_network(self):
        s = self.run_session({'MOCK_UID': '2000'}, expected_exit=1, active=False)
        self.assertFalse(any(c[0] in ('ip', 'iptables', 'ip6tables', 'settings') for c in s['calls']))

    def test_partial_failure_rolls_back(self):
        self.run_session({'MOCK_FAIL_DNS': '1'}, expected_exit=1, active=False)


if __name__ == '__main__':
    unittest.main()
