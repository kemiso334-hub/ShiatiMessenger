#!/usr/bin/env python3
"""Owner admin + ban + registration-rule tests (REST). Server must be up on :8787
with MESSENGER_OWNER=owner@example.com and a FRESH database."""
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
        return e.code, json.loads(r_json(e) or "{}")

def r_json(e):
    try:
        return e.read().decode()
    except Exception:
        return "{}"

def check(cond, msg):
    print(("PASS: " if cond else "FAIL: ") + msg)
    if not cond:
        sys.exit(1)

def main():
    # username-only registration is rejected now
    s, r = call("POST", "/api/register", {"username": "onlyname", "password": "secret1"})
    check(s == 400 and r.get("error") == "email_or_phone_required",
          f"username-only register rejected -> {s} {r}")

    # owner registers by email -> role owner + verified
    s, r = call("POST", "/api/register", {"email": "Owner@Example.com", "password": "ownerpass"})
    check(s == 201 and r.get("role") == "owner" and r.get("contact_verified") is True,
          f"owner register by email -> {s} {r}")
    t_owner, owner_name = r["token"], r["username"]

    # badger registers by phone only
    s, r = call("POST", "/api/register", {"phone": "+964 770 999 8888", "password": "badgerpass"})
    check(s == 201 and r.get("role") == "user" and r["phone"] == "+9647709998888",
          f"badger register by phone -> {s} {r}")
    t_bad, bad_name = r["token"], r["username"]

    # carol by email
    s, r = call("POST", "/api/register", {"email": "carol@example.com", "password": "carolpass"})
    check(s == 201, f"carol register -> {s} {r}")
    t_carol = r["token"]

    # non-owner cannot use admin endpoints
    s, r = call("GET", "/api/admin/users", token=t_bad)
    check(s == 403 and r.get("error") == "forbidden_admin", f"non-owner admin users -> {s} {r}")

    # owner lists all users (owner first, verified flags)
    s, r = call("GET", "/api/admin/users", token=t_owner)
    users = r.get("users", [])
    check(s == 200 and len(users) == 3 and users[0]["role"] == "owner"
          and users[0]["email"] == "owner@example.com" and users[0]["contact_verified"] is True,
          f"owner lists users -> {[u['username'] for u in users]}")
    bad_id = next(u["id"] for u in users if u["username"] == bad_name)
    owner_id = users[0]["id"]

    # badger creates a group with carol and posts a nasty message
    s, r = call("POST", "/api/groups", {"name": "نادي المسيئين", "members": ["carol@example.com"]}, token=t_bad)
    check(s == 201, f"badger creates group -> {s} {r}")
    gid = r["id"]
    s, r = call("POST", f"/api/groups/{gid}/messages", {"body": "رسالة مسيئة"}, token=t_bad)
    check(s == 201, f"badger posts -> {s} {r}")

    # owner (not a member) sees ALL groups + messages
    s, r = call("GET", "/api/admin/groups", token=t_owner)
    gs = r.get("groups", [])
    check(s == 200 and len(gs) == 1 and gs[0]["name"] == "نادي المسيئين"
          and gs[0]["creator_name"] == bad_name and gs[0]["message_count"] == 1,
          f"owner sees all groups -> {gs}")
    s, r = call("GET", f"/api/admin/groups/{gid}/messages", token=t_owner)
    check(s == 200 and r["messages"][0]["body"] == "رسالة مسيئة" and r["messages"][0]["from"] == bad_name,
          f"owner reads group messages without membership -> {r}")

    # owner cannot ban himself
    s, r = call("POST", f"/api/admin/users/{owner_id}/ban", {}, token=t_owner)
    check(s == 400 and r.get("error") == "cannot_ban_self", f"ban self rejected -> {s} {r}")

    # ban badger: login + existing token both blocked
    s, r = call("POST", f"/api/admin/users/{bad_id}/ban", {}, token=t_owner)
    check(s == 200 and r["user"]["status"] == "banned", f"owner bans badger -> {s} {r}")
    s, r = call("POST", "/api/login", {"identifier": bad_name, "password": "badgerpass"})
    check(s == 403 and r.get("error") == "banned", f"banned login blocked -> {s} {r}")
    s, r = call("GET", "/api/conversations", token=t_bad)
    check(s == 403 and r.get("error") == "banned", f"banned token blocked -> {s} {r}")

    s, r = call("GET", f"/api/users?q={bad_name}", token=t_carol)
    check(s == 200 and r.get("users") == [], f"banned user excluded from search -> {r}")

    # unban restores access
    s, r = call("POST", f"/api/admin/users/{bad_id}/unban", {}, token=t_owner)
    check(s == 200 and r["user"]["status"] == "active", f"owner unbans badger -> {s} {r}")
    s, r = call("POST", "/api/login", {"identifier": bad_name, "password": "badgerpass"})
    check(s == 200, f"unbanned login works -> {s} {r}")

    # app kill switch: owner stops the app for everyone (owner stays in)
    s, r = call("GET", "/api/app-status")
    check(s == 200 and r.get("enabled") is True, f"app-status public enabled -> {r}")
    s, r = call("POST", "/api/admin/app", {"enabled": False}, token=t_owner)
    check(s == 200 and r.get("enabled") is False, f"owner stops app -> {s} {r}")
    s, r = call("GET", "/api/app-status")
    check(s == 200 and r.get("enabled") is False, f"app-status disabled -> {r}")
    s, r = call("POST", "/api/login", {"identifier": bad_name, "password": "badgerpass"})
    check(s == 403 and r.get("error") == "app_disabled", f"user login blocked while stopped -> {s} {r}")
    s, r = call("GET", "/api/conversations", token=t_bad)
    check(s == 403 and r.get("error") == "app_disabled", f"user token blocked while stopped -> {s} {r}")
    s, r = call("POST", "/api/login", {"identifier": "owner@example.com", "password": "ownerpass"})
    check(s == 200 and r.get("role") == "owner", f"owner still logs in while stopped -> {s}")
    s, r = call("GET", "/api/admin/users", token=t_owner)
    check(s == 200 and len(r.get("users", [])) == 3, f"owner admin works while stopped -> {s}")
    s, r = call("POST", "/api/admin/app", {"enabled": True}, token=t_owner)
    check(s == 200 and r.get("enabled") is True, f"owner restarts app -> {s} {r}")
    s, r = call("POST", "/api/login", {"identifier": bad_name, "password": "badgerpass"})
    check(s == 200, f"user login works after restart -> {s}")

    # owner login response carries role
    s, r = call("POST", "/api/login", {"identifier": "owner@example.com", "password": "ownerpass"})
    check(s == 200 and r.get("role") == "owner", f"owner login role -> {r.get('role')}")

    # search: exact full username only (no partial, no email, case-insensitive)
    s, r = call("GET", "/api/users?q=own", token=t_carol)
    check(s == 200 and r.get("users") == [], f"partial search finds nothing -> {r}")
    s, r = call("GET", f"/api/users?q={owner_name.upper()}", token=t_carol)
    check(s == 200 and [u["username"] for u in r["users"]] == [owner_name],
          f"exact username search (any case) -> {r}")
    s, r = call("GET", "/api/users?q=owner@example.com", token=t_carol)
    check(s == 200 and r.get("users") == [], f"email search finds nothing -> {r}")
    s, r = call("GET", "/api/users?q=", token=t_carol)
    check(s == 200 and r.get("users") == [], f"empty search finds nothing -> {r}")
    s, r = call("GET", f"/api/users?q={bad_name}", token=t_carol)
    check(s == 200 and [u["username"] for u in r["users"]] == [bad_name], f"exact badger search -> {r}")

    # change password: wrong current rejected, correct changes, old stops working
    s, r = call("POST", "/api/change-password", {"current_password": "wrongpass", "new_password": "carolnew1"}, token=t_carol)
    check(s == 401 and r.get("error") == "wrong_current_password", f"wrong current password rejected -> {s} {r}")
    s, r = call("POST", "/api/change-password", {"current_password": "carolpass", "new_password": "carolnew1"}, token=t_carol)
    check(s == 200 and r.get("ok") is True, f"change password ok -> {s} {r}")
    s, r = call("POST", "/api/login", {"identifier": "carol@example.com", "password": "carolpass"})
    check(s == 401, f"old password no longer works -> {s}")
    s, r = call("POST", "/api/login", {"identifier": "carol@example.com", "password": "carolnew1"})
    check(s == 200, f"new password works -> {s}")

    print("ALL ADMIN TESTS PASSED")

if __name__ == "__main__":
    main()
