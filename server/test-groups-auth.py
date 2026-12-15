#!/usr/bin/env python3
"""Groups + email/phone auth gate test (REST). Server must be up on :8787.
Uses accounts alice/secret1 and bob/hunter22 if present (registers if needed is
NOT done for them: they must exist from phase 2/3 data or be created here)."""
import json, sys, urllib.request, urllib.error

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

def ensure_user(username, password, extra=None):
    # التسجيل يتطلب بريداً أو هاتفاً؛ اسم المستخدم وحده لاسم العرض فقط
    body = {"username": username, "email": username + "@example.com", "password": password}
    if extra:
        body.update(extra)
    s, r = call("POST", "/api/register", body)
    if s == 201:
        return r["token"], r
    s, r = call("POST", "/api/login", {"identifier": username, "password": password})
    check(s == 200, f"login {username}")
    return r["token"], r

def main():
    # --- email-only registration + login by email and derived username ---
    s, r = call("POST", "/api/register", {"email": "GroupAlice@Example.com", "password": "secret9"})
    if s == 409:
        s, r = call("POST", "/api/login", {"identifier": "groupalice@example.com", "password": "secret9"})
        check(s == 200, "login by email (existing)")
    else:
        check(s == 201 and r.get("username"), f"register by email only -> derived username {r.get('username')}")
    derived = r.get("username")
    s, r2 = call("POST", "/api/login", {"identifier": "groupalice@example.com", "password": "secret9"})
    check(s == 200 and r2.get("username") == derived, "login by email works")
    s, r3 = call("POST", "/api/login", {"identifier": derived, "password": "secret9"})
    check(s == 200, "login by derived username works")
    s, r4 = call("POST", "/api/register", {"email": "groupalice@example.com", "password": "whatever1"})
    check(s == 409 and r4.get("error") == "email_taken", "duplicate email -> 409 email_taken")
    s, r5 = call("POST", "/api/register", {"email": "not-an-email", "password": "secret9"})
    check(s == 400 and r5.get("error") == "invalid_email", "invalid email -> 400")

    # --- phone-only registration + login by phone ---
    s, r = call("POST", "/api/register", {"phone": "+964 770 123 4567", "password": "secret9"})
    if s == 409:
        s, r = call("POST", "/api/login", {"identifier": "+9647701234567", "password": "secret9"})
        check(s == 200, "login by phone (existing)")
    else:
        check(s == 201 and r.get("phone") == "+9647701234567", f"register by phone only -> normalized {r.get('phone')}")
    s, r2 = call("POST", "/api/login", {"identifier": "+964 770 123 4567", "password": "secret9"})
    check(s == 200, "login by spaced phone works")

    # --- main group flow with alice/bob/carol ---
    ta, _ = ensure_user("alice", "secret1")
    tb, _ = ensure_user("bob", "hunter22")
    tc, _ = ensure_user("carol", "carolpass")

    s, g = call("POST", "/api/groups", {"name": "عائلة", "members": ["bob", "carol"]}, token=ta)
    check(s == 201 and g.get("id") and set(g.get("members", [])) == {"alice", "bob", "carol"},
          f"create group with members -> {g}")
    gid = g["id"]

    s, r = call("GET", "/api/groups", token=tb)
    mine = [x for x in r.get("groups", []) if x["id"] == gid]
    check(s == 200 and len(mine) == 1 and mine[0]["unread"] == 0 and mine[0]["member_count"] == 3,
          f"bob lists group unread0 -> {mine}")

    s, m = call("POST", f"/api/groups/{gid}/messages", {"body": "مرحبا بالمجموعة"}, token=ta)
    check(s == 201 and m.get("groupId") == gid, "alice posts group message")

    s, r = call("GET", f"/api/groups/{gid}/messages?after=0", token=tb)
    msgs = r.get("messages", [])
    check(s == 200 and len(msgs) == 1 and msgs[0]["body"] == "مرحبا بالمجموعة" and msgs[0]["read"] is False,
          "bob sees group message unread")

    s, r = call("GET", "/api/groups", token=tb)
    check(r["groups"][0]["unread"] >= 1, "bob group unread >=1")

    s, r = call("POST", f"/api/groups/{gid}/read", {}, token=tb)
    check(s == 200, "bob marks group read")
    s, r = call("GET", f"/api/groups/{gid}/messages?after=0", token=ta)
    check(r["messages"][0]["read"] is False, "alice msg still unread (carol pending)")

    s, r = call("POST", f"/api/groups/{gid}/read", {}, token=tc)
    check(s == 200, "carol marks group read")
    s, r = call("GET", f"/api/groups/{gid}/messages?after=0", token=ta)
    check(r["messages"][0]["read"] is True, "alice msg read=true after all members read")

    # non-member forbidden
    td, _ = ensure_user("dave", "davepass")
    s, r = call("GET", f"/api/groups/{gid}/messages?after=0", token=td)
    check(s == 403, "non-member GET group messages -> 403")
    s, r = call("POST", f"/api/groups/{gid}/messages", {"body": "intruder"}, token=td)
    check(s == 403, "non-member POST group message -> 403")

    # add member by email identifier
    s, r = call("POST", f"/api/groups/{gid}/members", {"username": "dave"}, token=ta)
    check(s == 200 and "dave" in r.get("members", []), "alice adds dave to group")
    s, r = call("GET", f"/api/groups/{gid}/messages?after=0", token=td)
    check(s == 200 and len(r.get("messages", [])) == 1, "new member can read history")

    print("ALL GROUPS/AUTH TESTS PASSED")

if __name__ == "__main__":
    main()
