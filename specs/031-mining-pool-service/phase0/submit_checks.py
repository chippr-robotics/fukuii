import json, os, sys, time, urllib.request
URL = "http://localhost:8546"
def rpc(m, p=None):
    body = json.dumps({"jsonrpc": "2.0", "id": 1, "method": m, "params": p or []}).encode()
    return json.load(urllib.request.urlopen(urllib.request.Request(URL, body, {"Content-Type": "application/json"}), timeout=10))
seen = {}  # number -> set(sealhash)
target_n = None
t0 = time.time()
while time.time() - t0 < 300:
    w = rpc("eth_getWork").get("result")
    if w:
        seen.setdefault(int(w[3], 16), set()).add(w[0])
    head = int(rpc("eth_blockNumber")["result"], 16)
    cands = [n for n in seen if n <= head and n >= 2]
    if cands:
        target_n = max(cands)
        break
    time.sleep(0.1)
if target_n is None:
    print("no mined block observed"); sys.exit(1)
blk = rpc("eth_getBlockByNumber", [hex(target_n), False])["result"]
nonce, mix = blk["nonce"], blk["mixHash"]
print(f"mined block {target_n} nonce {nonce} mix {mix[:18]}.. candidates {len(seen[target_n])}")
right = [h for h in seen[target_n] if rpc("eth_submitWork", [nonce, h, mix])["result"]]
print(f"correct nonce+mix accepted for {len(right)} of {len(seen[target_n])} sealhashes (expect exactly 1: the sealed template)")
if right:
    wrong_mix = "0x" + "ab" * 32
    r = rpc("eth_submitWork", [nonce, right[0], wrong_mix])["result"]
    print(f"P0-4b correct nonce + wrong mix -> {r} (expect false)")
    r2 = rpc("eth_submitWork", ["0x" + os.urandom(8).hex(), right[0], "0x" + os.urandom(32).hex()])["result"]
    print(f"P0-4a random nonce + random mix -> {r2} (expect false)")
print("head after:", int(rpc("eth_blockNumber")["result"], 16))
