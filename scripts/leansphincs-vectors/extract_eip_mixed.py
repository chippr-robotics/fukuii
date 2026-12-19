"""The leanSPHINCS verifier input of EIP-8141's mixed signature vector (ethereum/EIPs#12932).

usage: python -I extract_eip_mixed.py <assets/eip-8141/mixed-signatures.json> <out file>

Decodes `rawTransaction` (type 0x06), finds the one PROOF frame targeting LEANSPHINCS_VERIFIER (0x81a3), checks that
its data starts with the claim of `resolvedClaims[1]` before substitution (lengths 40, 40, the public key, then 40 zero
bytes for `msg`) and that the resolved `msg` is `wideSigHash`. The verifier input is that resolved claim followed by
the frame's proof (its data after byte 82): 6,854 bytes. leanVM (py_lean_pq.sphincs_verify) gives the expected answer.
"""
import json, sys
import py_lean_pq as lpq

def dec(b, i=0):
    p = b[i]
    if p < 0x80: return b[i:i+1], i+1
    if p < 0xb8: n = p-0x80; return b[i+1:i+1+n], i+1+n
    if p < 0xc0: ll = p-0xb7; n = int.from_bytes(b[i+1:i+1+ll],'big'); s=i+1+ll; return b[s:s+n], s+n
    if p < 0xf8: n = p-0xc0; s=i+1
    else: ll=p-0xf7; n=int.from_bytes(b[i+1:i+1+ll],'big'); s=i+1+ll
    out=[]; j=s
    while j < s+n:
        x, j = dec(b, j); out.append(x)
    return out, s+n

d = json.load(open(sys.argv[1]))
raw = bytes.fromhex(d['rawTransaction'][2:])
assert raw[0] == 6
tx, end = dec(raw, 1); assert end == len(raw)
frames = tx[4]
lean = [f for f in frames if f[2] == bytes.fromhex('81a3').rjust(20, b'\0')]
assert len(lean) == 1
f = lean[0]
data = f[-1]
claim = bytes.fromhex(d['resolvedClaims'][1][2:])
assert data[:42] == claim[:42] and data[42:82] == bytes(40)
wide = bytes.fromhex(d['wideSigHash'][2:])
assert claim[42:] == wide and len(claim) == 82
inp = claim + data[82:]
assert len(inp) == 6854
pk, msg, sig = inp[2:42], inp[42:82], inp[82:]
try:
    lpq.sphincs_verify(pk, msg, sig); ok = True
except lpq.LeanPqError:
    ok = False
print('leanVM', ok)
print('pk', pk.hex()); print('msg', msg.hex())
with open(sys.argv[2], 'w') as o:
    o.write(f"# EIP-8141 assets/eip-8141/mixed-signatures.json at ethereum/EIPs#12932 head 4cebdca7c381465dfe83f761be46786e8c63489c: the leanSPHINCS frame's resolved claim (resolvedClaims[1]) then its proof (frame data after byte 82); leanVM {lpq.__version__} answered {int(ok)}\n")
    o.write(f"mixed-signatures {int(ok)} {inp.hex()}\n")
