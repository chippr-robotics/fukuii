"""Frame-pool admission vectors from the tests-hegota-devnet@v0.1.0 fixtures (spec 033 T007, slice P2).

Usage: python3 -I scripts/frame-pool-vectors/extract.py <unpacked fixtures dir> > frame-pool-vectors.txt

Reads blockchain_tests/for_bogota/bogota/eip8141_frame_transactions/**, decodes every block's RLP and keeps its
type-0x06 transactions. Labels (one line each: `label source rawhex`):
  claims-hold       a tx of a block the fixture accepts, with a proof frame to a protocol verifier (0x81a1 or 0x81a3);
                    one per test file and verifier kind, at most 8 with leanSPHINCS
  claim-fails       the only tx of a block protocol_verifier_claims or protocol_verifier_gas rejects; at most 12 with
                    leanSPHINCS
  static-violation  the only tx of a block frame_constraints, proof_frame_static_constraints,
                    expiry_verifier_constraints or invalid_tx_fields rejects with TYPE_6_INVALID_FRAME_FORMAT
"""
import json, sys, os, glob
def dec(b, i=0):
    p=b[i]
    if p<0x80: return b[i:i+1], i+1
    if p<0xb8: l=p-0x80; return b[i+1:i+1+l], i+1+l
    if p<0xc0: ll=p-0xb7; l=int.from_bytes(b[i+1:i+1+ll],'big'); s=i+1+ll; return b[s:s+l], s+l
    if p<0xf8: l=p-0xc0; s=i+1
    else: ll=p-0xf7; l=int.from_bytes(b[i+1:i+1+ll],'big'); s=i+1+ll
    out=[]; j=s
    while j<s+l:
        x,j=dec(b,j); out.append(x)
    return out, s+l
def raw(b, i=0):
    _, j = dec(b, i); return b[i:j]
root=sys.argv[1]
rows=[]
for f in sorted(glob.glob(os.path.join(root,'blockchain_tests/for_bogota/bogota/eip8141_frame_transactions/**/*.json'), recursive=True)):
    d=json.load(open(f))
    for name,t in d.items():
        for bi,blk in enumerate(t.get('blocks',[])):
            if 'rlp' not in blk: continue
            b=bytes.fromhex(blk['rlp'][2:])
            try: block,_=dec(b)
            except Exception: continue
            exc=blk.get('expectException','')
            for tx in block[1]:
                if isinstance(tx,bytes) and tx[:1]==b'\x06':
                    try: body,_=dec(tx,1)
                    except Exception: continue
                    frames=body[4]
                    if not isinstance(frames,list) or any(not isinstance(fr,list) for fr in frames): continue
                    def iv(x): return int.from_bytes(x,'big') if x else 0
                    shape=[(iv(fr[0]),iv(fr[1]),fr[2].hex()) for fr in frames]
                    rows.append((os.path.relpath(f,root), name.split('::')[-1], bi, exc, shape, len(body[6]), tx.hex()))
import collections
rows=[json.loads(json.dumps(r)) for r in rows]
PV=('00000000000000000000000000000000000081a1','00000000000000000000000000000000000081a3')
cnt=collections.Counter((r[0],r[1],r[2]) for r in rows)
out={}; perfile=collections.Counter(); leanHold=0
for r in rows:
    f=r[0].split('/')[-1].replace('.json',''); single=cnt[(r[0],r[1],r[2])]==1
    pvs=[x[2] for x in r[4] if x[0]==3 and x[2] in PV]
    if not r[3] and pvs:
        lean = PV[1] in pvs
        key=(f,'lean' if lean else 'k1')
        if perfile[key]>=1 or (lean and leanHold>=8): continue
        perfile[key]+=1; leanHold+=lean; lab='claims-hold'
    elif r[3] and single and f in('protocol_verifier_claims','protocol_verifier_gas'): lab='claim-fails'
    elif r[3] and single and 'TYPE_6_INVALID_FRAME_FORMAT' in r[3] and f in ('frame_constraints','proof_frame_static_constraints','expiry_verifier_constraints','invalid_tx_fields'): lab='static-violation'
    else: continue
    if r[6] in out: continue
    if lab=='claim-fails' and PV[1] in [x[2] for x in r[4] if x[0]==3]:
        leanFail=sum(1 for v in out.values() if v[0]=='claim-fails' and v[2])
        if leanFail>=12: continue
    out[r[6]]=(lab,f+'/'+r[1].split('::')[-1].replace(' ','')+'/block'+str(r[2]), PV[1] in [x[2] for x in r[4] if x[0]==3])
for raw,(lab,src,_) in out.items():
    print(lab, src, raw)
