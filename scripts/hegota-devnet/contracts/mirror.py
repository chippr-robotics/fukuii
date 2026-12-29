"""A line-for-line Python mirror of LeanSphincsOwner.sol, checked against py_lean_pq (B-992, B-1277). Offline: no node.

    python -I contracts/mirror.py
"""
import os, sys
import py_lean_pq as lpq
from eth_hash.auto import keccak
N=20; OPENING=220; WOTS_SIG=804
FRAME=b"\x00\x12leanSPHINCS:160-v1"
def adrs(layer,tree,typ,kp,w2,w3):
    v=(layer<<168)|(tree<<104)|(typ<<96)|(kp<<64)|(w2<<32)|w3
    return v.to_bytes(22,'big')
def th(p,a,*xs): return keccak(p+a+b"".join(xs))[:20]
def digit(d,i): return (int.from_bytes(d,'big')>>(252-4*i))&0xf
def verify(key,msg32,proof):
    if len(proof)!=40+6772 or keccak(proof[:40])!=key: return False
    p,root,sig=proof[0:20],proof[20:40],proof[40:]
    d=keccak(sig[0:20]+p+root+FRAME+msg32+b"\0"*8)
    top=int.from_bytes(d[22:26],"big")%(1<<25); index=top*32+(d[26]%32); indices=int.from_bytes(d,'big')
    tree=index>>5; leaf=index&31; roots=b""
    for c in range(17):
        at=N+c*OPENING; s=(indices>>(256-10*(c+1)))&1023
        node=th(p,adrs(0,tree,3,leaf,0,(c<<10)+s),sig[at:at+N])
        for z in range(10):
            sib=sig[at+N+z*N:at+2*N+z*N]; h=z+1; a=adrs(0,tree,3,leaf,h,(c<<(10-h))+(s>>h))
            node=th(p,a,node,sib) if ((s>>z)&1)==0 else th(p,a,sib,node)
        roots+=node
    m=th(p,adrs(0,tree,4,leaf,0,0),roots)
    for layer in range(3):
        shift=layer*5; height=20 if layer==2 else 5
        tree=(index>>shift)>>height; leaf=(index>>shift)&((1<<height)-1); at=3760+layer*904
        d=keccak(p+adrs(layer,tree,7,leaf,0,0)+m+sig[at:at+4])
        if sum(digit(d,i) for i in range(40))!=375: return False
        ends=b""
        for i in range(40):
            f=at+4+i*N; v=sig[f:f+N]
            for j in range(digit(d,i),15): v=th(p,adrs(layer,tree,0,leaf,i,j),v)
            ends+=v
        pk=th(p,adrs(layer,tree,1,leaf,0,0),ends); pa=at+WOTS_SIG
        for z in range(height):
            sib=sig[pa+z*N:pa+z*N+N]; a=adrs(layer,tree,2,0,z+1,leaf>>(z+1))
            pk=th(p,a,pk,sib) if ((leaf>>z)&1)==0 else th(p,a,sib,pk)
        m=pk
    return m==root
def ref(key,msg32,proof):
    if len(proof)!=6812 or keccak(proof[:40])!=key: return False
    try: lpq.sphincs_verify(proof[:40],msg32+b"\0"*8,proof[40:]); return True
    except lpq.LeanPqError: return False
import random; rnd=random.Random(1271); bad=0; n=0
for k in range(3):
    sk=lpq.SphincsSecretKey.from_seed(keccak(b"b992-%d"%k)); pk=sk.public_key; key=keccak(pk)
    for t in range(4):
        m=keccak(b"m%d%d"%(k,t)); pr=pk+sk.sign(m+b"\0"*8)
        cases=[(key,m,pr)]+[(key,keccak(m),pr)]
        for _ in range(25):
            q=bytearray(pr); i=rnd.randrange(len(q)); q[i]^=1<<rnd.randrange(8); cases.append((key,m,bytes(q)))
        for c in cases:
            n+=1; a,b=verify(*c),ref(*c)
            if a!=b: bad+=1; print("MISMATCH",a,b)
        assert verify(key,m,pr)
print(f"{n} cases, {bad} mismatches")
