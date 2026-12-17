"""A line-for-line Python mirror of LeanSphincsOwner.sol, checked against py_lean_pq (B-992). Offline: no node.

    python -I contracts/mirror.py
"""
import os, sys
import py_lean_pq as lpq
from eth_hash.auto import keccak
N=18; OPENING=198; WOTS_SIG=652
FRAME=b"\x00\x28leanSPHINCS:n18:h5.5.18:k16a10w16v36T340"
def adrs(layer,tree,typ,kp,w2,w3):
    v=(layer<<168)|(tree<<104)|(typ<<96)|(kp<<64)|(w2<<32)|w3
    return v.to_bytes(22,'big')
def th(p,a,*xs): return keccak(p+a+b"".join(xs))[:18]
def digit(d,i): return (int.from_bytes(d,'big')>>(252-4*i))&0xf
def verify(key,msg32,proof):
    if len(proof)!=36+5646 or keccak(proof[:36])!=key: return False
    p,root,sig=proof[0:18],proof[18:36],proof[36:]
    d=keccak(sig[0:18]+p+root+FRAME+msg32+b"\0"*4)
    top=((d[20]<<16)|(d[21]<<8)|d[22])%(1<<23); index=top*32+(d[23]%32); indices=int.from_bytes(d,'big')
    tree=index>>5; leaf=index&31; roots=b""
    for c in range(16):
        at=N+c*OPENING; s=(indices>>(256-10*(c+1)))&1023
        node=th(p,adrs(0,tree,3,leaf,0,(c<<10)+s),sig[at:at+N])
        for z in range(10):
            sib=sig[at+N+z*N:at+2*N+z*N]; h=z+1; a=adrs(0,tree,3,leaf,h,(c<<(10-h))+(s>>h))
            node=th(p,a,node,sib) if ((s>>z)&1)==0 else th(p,a,sib,node)
        roots+=node
    m=th(p,adrs(0,tree,4,leaf,0,0),roots)
    for layer in range(3):
        shift=layer*5; height=18 if layer==2 else 5
        tree=(index>>shift)>>height; leaf=(index>>shift)&((1<<height)-1); at=3186+layer*742
        d=keccak(p+adrs(layer,tree,7,leaf,0,0)+m+sig[at:at+4])
        if sum(digit(d,i) for i in range(36))!=340: return False
        ends=b""
        for i in range(36):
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
    if len(proof)!=5682 or keccak(proof[:36])!=key: return False
    try: lpq.sphincs_verify(proof[:36],msg32+b"\0"*4,proof[36:]); return True
    except lpq.LeanPqError: return False
import random; rnd=random.Random(1271); bad=0; n=0
for k in range(3):
    sk=lpq.SphincsSecretKey.from_seed(keccak(b"b992-%d"%k)); pk=sk.public_key; key=keccak(pk)
    for t in range(4):
        m=keccak(b"m%d%d"%(k,t)); pr=pk+sk.sign(m+b"\0"*4)
        cases=[(key,m,pr)]+[(key,keccak(m),pr)]
        for _ in range(25):
            q=bytearray(pr); i=rnd.randrange(len(q)); q[i]^=1<<rnd.randrange(8); cases.append((key,m,bytes(q)))
        for c in cases:
            n+=1; a,b=verify(*c),ref(*c)
            if a!=b: bad+=1; print("MISMATCH",a,b)
        assert verify(key,m,pr)
print(f"{n} cases, {bad} mismatches")
