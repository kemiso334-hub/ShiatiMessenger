#!/usr/bin/env python3
"""Phase 2 gate test: user search, conversations, history sync, read marking.
Run with server up on :8787 (fresh DB recommended)."""
import json, sys, time, urllib.request, urllib.error

BASE = "http://127.0.0.1:8787"

def call(method, path, body=None, token=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(BASE + path, data=data, method=method)
    if data:
        req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            return r.status, json.loads(r.read().decode() or "{}")
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read().decode() or "{}")

def check(cond, msg):
    print(("PASS: " if cond else "FAIL: ") + msg)
    if not cond:
        sys.exit(1)

def main():
    for _ in range(30):
        try:
            s, _ = call("GET", "/health")
            if s == 200:
                break
        except Exception:
            time.sleep(0.3)

    s, a = call("POST", "/api/register", {"username": "alice", "password": "secret1"})
    check(s == 201, "register alice")
    s, b = call("POST", "/api/register", {"username": "bob", "password": "hunter22"})
    check(s == 201, "register bob")
    s, c = call("POST", "/api/register", {"username": "carol", "password": "carolpass"})
    check(s == 201, "register carol")
    ta, tb = a["token"], b["token"]

    s, r = call("GET", "/api/users?q=bo", token=ta)
    check(s == 200 and [u["username"] for u in r["users"]] == ["bob"], "search q=bo -> bob only")
    s, r = call("GET", "/api/users?q=", token=ta)
    check(s == 200 and sorted(u["username"] for u in r["users"]) == ["bob", "carol"], "search empty -> others excl self")
    s, r = call("GET", "/api/users?q=alice", token=ta)
    check(s == 200 and r["users"] == [], "search self excluded")
    s, r = call("GET", "/api/users?q=bo")
    check(s == 401, "no token -> 401")

    s, m1 = call("POST", "/api/messages", {"to": "bob", "body": "مرحبا bob"}, token=ta)
    check(s == 201, "alice->bob #1")
    s, m2 = call("POST", "/api/messages", {"to": "alice", "body": "أهلا alice"}, token=tb)
    check(s == 201, "bob->alice")
    s, m3 = call("POST", "/api/messages", {"to": "bob", "body": "كيف حالك؟"}, token=ta)
    check(s == 201, "alice->bob #2")

    s, r = call("GET", "/api/conversations", token=ta)
    conv = r["conversations"]
    check(s == 200 and len(conv) == 1 and conv[0]["username"] == "bob"
          and conv[0]["last_body"] == "كيف حالك؟" and conv[0]["unread"] == 1,
          f"alice conversations last+unread1 -> {conv}")
    s, r = call("GET", "/api/conversations", token=tb)
    check(s == 200 and r["conversations"][0]["unread"] == 2, "bob conversations unread=2")

    s, r = call("GET", "/api/messages?user=bob&after=0", token=ta)
    check(s == 200 and len(r["messages"]) == 3 and r["messages"][0]["body"] == "مرحبا bob"
          and r["messages"][-1]["body"] == "كيف حالك؟", "history alice<->bob chronological 3")
    s, r = call("GET", f"/api/messages?user=bob&after={m2['id']}", token=ta)
    check(s == 200 and len(r["messages"]) == 1 and r["messages"][0]["id"] == m3["id"], "history after= sync cursor")

    s, r = call("POST", "/api/messages", {"to": "nobody", "body": "hi"}, token=ta)
    check(s == 404, "send to unknown -> 404")
    s, r = call("POST", "/api/messages", {"to": "alice", "body": "self"}, token=ta)
    check(s == 400, "send to self -> 400")

    s, r = call("POST", "/api/messages/read", {"from": "bob"}, token=ta)
    check(s == 200, "mark bob msgs read (alice)")
    s, r = call("GET", "/api/conversations", token=ta)
    check(r["conversations"][0]["unread"] == 0, "alice unread now 0")
    s, r = call("GET", "/api/messages?user=alice&after=0", token=tb)
    check(all(m["read"] for m in r["messages"] if m["from"] == "bob"), "bob sees his messages as read")

    print("ALL PHASE2 TESTS PASSED")

if __name__ == "__main__":
    main()
