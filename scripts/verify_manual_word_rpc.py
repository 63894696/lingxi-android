#!/usr/bin/env python3
"""真机 OpenAPI RPC 验证：手工造词反复上屏后排序不再递减。
前置: adb forward tcp:23331 tcp:23331 且输入法 OpenAPI 已开启。
判定: 以造词后初始排名为基线，反复 learn 后排名不下滑即修复成功。
"""
import json, subprocess

URL = "http://127.0.0.1:23331/rpc"
PY, WORD = "xxx", "Xy"
_id = [0]

def rpc(method, params):
    _id[0] += 1
    body = json.dumps({"jsonrpc": "2.0", "id": _id[0], "method": method, "params": params}, ensure_ascii=False)
    out = subprocess.run(
        ["curl", "-s", "-X", "POST", URL, "-H", "Content-Type: application/json; charset=utf-8",
         "--data-binary", body],
        capture_output=True, text=True, encoding="utf-8", timeout=10,
    ).stdout.strip()
    return json.loads(out) if out else {}

print("[status]", rpc("status", {}).get("result"))
print("[setup]", rpc("user_add_pos", {"pinyin": PY, "word": WORD, "pos": 1}).get("result"))

def rank():
    d = rpc("query", {"pinyin": PY})
    cands = d.get("result", {}).get("candidates", [])
    return next((i + 1 for i, c in enumerate(cands) if c == WORD), 0), cands[:5]

base, top = rank()
print(f"造词后(上屏0次):  排名#{base}  前5={top}")
if base == 0:
    print("RESULT: INCONCLUSIVE")
    raise SystemExit(2)
ok = True
for i in range(1, 13):
    rpc("learn", {"pinyin": PY, "word": WORD})
    hit, top = rank()
    flag = "" if hit == base else "  <-- 排名变化(异常)"
    print(f"第{i:>2}次上屏后:   排名#{hit}  前5={top}{flag}")
    if hit != base:
        ok = False
print("RESULT:", "PASS 真机手工词反复上屏排名稳定" if ok else "FAIL 排名发生递减")
