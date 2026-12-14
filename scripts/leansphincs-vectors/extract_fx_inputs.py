"""Extract every LEANSPHINCS_VERIFIER (0x81a3) input of EEST blockchain fixtures whole, with leanVM's verdict.

usage: python3 -I extract_fx_inputs.py <lean-sphincs>/evm/sphincs.py <fixtures>/blockchain_tests <out_file>
(run with a Python that has py-lean-pq installed; sphincs.py supplies Keccak-256 and a second opinion)

Where extract_fx.py keeps the scheme triple (pk, msg || 00000000, sig) of 5,746-byte inputs, this keeps the verifier
input itself, `key || msg || proof` of any length, the fixture's own `key` included, so the key check and the length
check are exercised too. A zero `msg` is replaced by the transaction's signature hash (EIP-8141 compute_sig_hash), as
the frame loop does before the verifier runs. Duplicate inputs are merged.

`expected` is EELS's leansphincs_verifier with leanVM (py_lean_pq.sphincs_verify, what EELS calls) as the scheme:
5,746 bytes, key == keccak256(pk), then verify(pk, msg || 00000000, sig). The script stops on any input where that
differs from the same verifier with sphincs.py as the scheme, or where a block the fixture accepts carries an input
leanVM refuses.

Out lines: `label verdict expected length input source`; verdict as in extract_fx.py.
"""
import importlib.util, json, os, re, sys

spec = importlib.util.spec_from_file_location("sphincs", sys.argv[1])
S = importlib.util.module_from_spec(spec); spec.loader.exec_module(S)
keccak = S.keccak256

def dec(b, i=0):
    p = b[i]
    if p < 0x80: return b[i:i+1], i+1
    if p < 0xb8: l = p-0x80; return b[i+1:i+1+l], i+1+l
    if p < 0xc0:
        ll = p-0xb7; l = int.from_bytes(b[i+1:i+1+ll], 'big'); s = i+1+ll; return b[s:s+l], s+l
    if p < 0xf8: l = p-0xc0; s = i+1
    else:
        ll = p-0xf7; l = int.from_bytes(b[i+1:i+1+ll], 'big'); s = i+1+ll
    out, j = [], s
    while j < s+l:
        x, j = dec(b, j); out.append(x)
    assert j == s+l
    return out, j

def enc(x):
    if isinstance(x, list):
        body = b''.join(enc(e) for e in x)
        return hdr(len(body), 0xc0) + body
    if len(x) == 1 and x[0] < 0x80: return x
    return hdr(len(x), 0x80) + x

def hdr(l, base):
    if l < 56: return bytes([base+l])
    lb = l.to_bytes((l.bit_length()+7)//8, 'big'); return bytes([base+55+len(lb)]) + lb

def ival(b): return int.from_bytes(b, 'big') if isinstance(b, (bytes, bytearray)) else -1
def ibytes(n): return n.to_bytes((n.bit_length()+7)//8, 'big') if n else b''

PROOF = 3
def sig_hash(payload):
    el = [list(f) for f in payload[4]]
    for f in el:
        if ival(f[0]) == PROOF:
            f[5] = [f[5][:64], ibytes(len(f[5]) - 64)]
    p = list(payload); p[4] = el
    return keccak(b'\x06' + enc(p))

import py_lean_pq as lpq
def lean(pk, m, sig):
    try:
        lpq.sphincs_verify(pk, m, sig); return True
    except lpq.LeanPqError:
        return False

root, out = sys.argv[2], sys.argv[3]
cases = {}
for dp, _, fs in sorted(os.walk(root)):
    for f in sorted(fs):
        if not f.endswith('.json'): continue
        path = os.path.join(dp, f)
        d = json.load(open(path))
        for name, t in d.items():
            for b in t.get('blocks', []):
                if 'rlp' not in b: continue
                try:
                    blk, _ = dec(bytes.fromhex(b['rlp'][2:]))
                except Exception:
                    continue
                if not isinstance(blk, list) or len(blk) < 2 or not isinstance(blk[1], list): continue
                valid = 'expectException' not in b
                for ti, txb in enumerate(blk[1]):
                    if isinstance(txb, list) or not txb or txb[0] != 6: continue
                    try:
                        payload, end = dec(txb, 1)
                    except Exception:
                        continue
                    if end != len(txb) or len(payload) < 5 or not isinstance(payload[4], list) or not all(isinstance(f, list) and len(f) == 6 for f in payload[4]): continue
                    sh = None
                    for fi, fr in enumerate(payload[4]):
                        if ival(fr[0]) != PROOF or ival(fr[2]) != 0x81a3: continue
                        data = bytes(fr[5])
                        if data[32:64] == bytes(32):
                            sh = sh or sig_hash(payload); data = data[:32] + sh + data[64:]
                        c = cases.setdefault(data, dict(valid=False, files=set()))
                        c['valid'] |= valid
                        c['files'].add(os.path.relpath(path, root) + '::' + name.split('::')[-1] + ('' if valid else '#rejected'))
n = bad = 0
with open(out, 'w') as o:
    for data, c in cases.items():
        n += 1
        if len(data) != 5746:
            exp = ref = False
        else:
            key, msg, pk, sig = data[:32], data[32:64], data[64:100], data[100:]
            keyok = key == keccak(pk)
            exp = keyok and lean(pk, msg + bytes(4), sig)
            ref = keyok and S.verify(pk, msg + bytes(4), sig)
        if exp != ref or (c['valid'] and not exp):
            bad += 1
            print('DISAGREE', sorted(c['files'])[0], 'leanVM', exp, 'sphincs.py', ref, 'fixture accepts', c['valid'], file=sys.stderr)
        path, rest = sorted(c['files'])[0].split('::', 1)
        test = rest.split('[')[0].removeprefix('test_')
        m = re.search(r'\[(.*)\]', rest)
        params = re.sub(r'fork_\w+?-|blockchain_test(_from_state_test)?-?|protocol_verifier_0x0+', '', m.group(1) if m else '').strip('-')
        label = test + ('.' + params if params else '')
        verdict = 'accepted-block' if c['valid'] else 'rejected-only'
        o.write(f"{label} {verdict} {int(exp)} {len(data)} {data.hex()} {path}\n")
print('inputs', n, 'disagreements', bad, file=sys.stderr)
assert bad == 0
