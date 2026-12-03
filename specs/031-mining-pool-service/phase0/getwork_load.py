import json, os, sys, time, threading, urllib.request, statistics
URL, RATE, SECS, PID = sys.argv[1], float(sys.argv[2]), float(sys.argv[3]), int(sys.argv[4])
body = json.dumps({"jsonrpc":"2.0","id":1,"method":"eth_getWork","params":[]}).encode()
lat, errs, lock = [], [], threading.Lock()
def call():
    t = time.perf_counter()
    try:
        r = urllib.request.urlopen(urllib.request.Request(URL, body, {"Content-Type":"application/json"}), timeout=10).read()
        ok = b"result" in r
        d = time.perf_counter() - t
        with lock:
            (lat if ok else errs).append(d if ok else r[:120])
    except Exception as e:
        with lock: errs.append(repr(e)[:120])
def cpu():
    f = open(f"/proc/{PID}/stat").read().split(")")[1].split()
    return (int(f[11]) + int(f[12])) / os.sysconf("SC_CLK_TCK")
c0, w0 = cpu(), time.time(); start = time.perf_counter(); n = 0; ths = []
while time.perf_counter() - start < SECS:
    th = threading.Thread(target=call, daemon=True); th.start(); ths.append(th); n += 1
    nxt = start + n / RATE; s = nxt - time.perf_counter()
    if s > 0: time.sleep(s)
for th in ths: th.join(12)
c1, w1 = cpu(), time.time()
q = sorted(lat); p = lambda x: q[min(len(q)-1, int(x*len(q)))]*1000 if q else float("nan")
print(json.dumps({"sent": n, "ok": len(lat), "errors": len(errs), "err_sample": [str(e) for e in errs[:3]],
  "lat_ms": {"mean": statistics.mean(lat)*1000 if lat else None, "p50": p(.5), "p95": p(.95), "p99": p(.99), "max": q[-1]*1000 if q else None},
  "node_cpu_s": round(c1-c0, 2), "wall_s": round(w1-w0, 1), "node_cpu_cores_avg": round((c1-c0)/(w1-w0), 3),
  "cpu_ms_per_call": round((c1-c0)*1000/max(1,len(lat)), 2)}, indent=1))
