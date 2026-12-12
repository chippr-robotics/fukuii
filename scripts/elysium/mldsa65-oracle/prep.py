import json, sys
ext = sys.argv[1]
out = []
w = json.load(open(f"{ext}/wyche65.json"))
for g in w["testGroups"]:
    for t in g["tests"]:
        out.append(dict(source="wycheproof", id=f"mldsa_65_verify_test tcId {t['tcId']}", comment=t["comment"],
                        pk=g["publicKey"], sig=t["sig"], msg=t["msg"], ctx=t.get("ctx", ""),
                        label=t["result"] == "valid", flags=t.get("flags", [])))
v = json.load(open(f"{ext}/acvp-sigver.json"))
for g in v["testGroups"]:
    if g["parameterSet"] == "ML-DSA-65" and g["signatureInterface"] == "external" and g["preHash"] == "pure":
        for t in g["tests"]:
            out.append(dict(source="acvp-sigVer", id=f"tg {g['tgId']} tc {t['tcId']}", comment=t["reason"],
                            pk=t["pk"], sig=t["signature"], msg=t["message"], ctx=t.get("context", ""),
                            label=t["testPassed"], flags=[]))
s = json.load(open(f"{ext}/acvp-siggen.json"))
for g in s["testGroups"]:
    if g["parameterSet"] == "ML-DSA-65" and g["signatureInterface"] == "external" and g["preHash"] == "pure":
        for t in g["tests"]:
            out.append(dict(source="acvp-sigGen", id=f"tg {g['tgId']} tc {t['tcId']}", comment="sigGen output",
                            pk=t["pk"], sig=t["signature"], msg=t["message"], ctx=t.get("context", ""),
                            label=True, flags=[]))
for o in out:
    for k in ("pk", "sig", "msg", "ctx"): o[k] = o[k].lower()
json.dump(out, open("cases.json", "w"))
print(len(out))
