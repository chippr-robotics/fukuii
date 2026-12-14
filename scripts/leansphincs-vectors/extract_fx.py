"""Extract the LEANSPHINCS_VERIFIER (0x81a3) inputs of EEST blockchain fixtures as leanSPHINCS verify vectors.

usage: python3 -I extract_fx.py <lean-sphincs>/evm/sphincs.py <fixtures>/blockchain_tests <out_file>

Every type-0x06 transaction of every block is decoded from the block RLP; each PROOF frame targeting 0x81a3 whose data
is key(32) || msg(32) || pk(36) || sig(5646) gives the scheme input (pk, msg || 00000000, sig), a zero msg replaced by
the signature hash (EIP-8141 compute_sig_hash), which is checked through the receipts: the transaction hash recomputed
from it must equal every receipt's transactionHash. Duplicate inputs are merged.

Out lines: `label verdict expected pk msg36 sig source`. verdict: `accepted-block` if the input is in a block the
fixture accepts (the claim held, so verify must be true), `rejected-only` if it appears only in blocks the fixture
rejects (the claim, or something else, failed). expected: evm/sphincs.py's answer; it must be 1 for accepted-block.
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

def tx_hash(payload):
    digests = b''.join(keccak(f[5][64:]) for f in payload[4] if ival(f[0]) == PROOF)
    return keccak(b'\x06' + enc([sig_hash(payload), keccak(digests)]))

root, out = sys.argv[2], sys.argv[3]
cases = {}  # (pk,msg,sig) -> dict
txhash_checked = txhash_bad = 0
for dp, _, fs in sorted(os.walk(root)):
    for f in sorted(fs):
        if not f.endswith('.json'): continue
        path = os.path.join(dp, f)
        d = json.load(open(path))
        for name, t in d.items():
            for b in t.get('blocks', []):
                if 'rlp' not in b: continue
                raw = bytes.fromhex(b['rlp'][2:])
                try:
                    blk, _ = dec(raw)
                except Exception:
                    continue
                if not isinstance(blk, list) or len(blk) < 2 or not isinstance(blk[1], list): continue
                valid = 'expectException' not in b
                receipts = b.get('receipts') or []
                for ti, txb in enumerate(blk[1]):
                    if isinstance(txb, list) or not txb or txb[0] != 6: continue
                    try:
                        payload, end = dec(txb, 1)
                    except Exception:
                        continue
                    if end != len(txb) or len(payload) < 5 or not isinstance(payload[4], list) or not all(isinstance(f, list) and len(f) == 6 for f in payload[4]): continue
                    if valid and ti < len(receipts) and 'transactionHash' in receipts[ti]:
                        txhash_checked += 1
                        if tx_hash(payload).hex() != receipts[ti]['transactionHash'][2:]:
                            txhash_bad += 1
                    sh = None
                    for fi, fr in enumerate(payload[4]):
                        if ival(fr[0]) != PROOF or ival(fr[2]) != 0x81a3: continue
                        data = fr[5]
                        if len(data) != 64 + 36 + 5646: continue
                        key, msg, pk, sig = data[:32], data[32:64], data[64:100], data[100:]
                        if msg == bytes(32):
                            sh = sh or sig_hash(payload); msg = sh
                        m36 = msg + bytes(4)
                        c = cases.setdefault((pk, m36, sig), dict(valid=False, files=set(), keyok=key == keccak(pk), gas=set()))
                        c['valid'] |= valid
                        c['gas'].add(ival(fr[3][0]))
                        c['files'].add(os.path.relpath(path, root) + '::' + name.split('::')[-1] + '#frame' + str(fi) + ('' if valid else '#rejected'))
print('tx hashes checked', txhash_checked, 'mismatched', txhash_bad, file=sys.stderr)
assert txhash_bad == 0
with open(out, 'w') as o:
    for (pk, m, sig), c in cases.items():
        ref = S.verify(pk, m, sig)
        assert ref or not c['valid'], 'a fixture accepts an input sphincs.py rejects'
        path, rest = sorted(c['files'])[0].split('::', 1)
        test = rest.split('[')[0].removeprefix('test_')
        params = re.search(r'\[(.*)\]', rest).group(1)
        params = re.sub(r'fork_\w+?-|blockchain_test(_from_state_test)?-?|protocol_verifier_0x0+', '', params).strip('-')
        label = test + ('.' + params if params else '')
        verdict = 'accepted-block' if c['valid'] else 'rejected-only'
        o.write(f"{label} {verdict} {int(ref)} {pk.hex()} {m.hex()} {sig.hex()} {path}\n")
        print(label, verdict, 'sphincs.py', ref, file=sys.stderr)
