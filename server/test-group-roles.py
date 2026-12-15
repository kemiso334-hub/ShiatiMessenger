#!/usr/bin/env python3
"""Group roles hierarchy tests: owner / deputy (one) / moderators / members.
Server must be up on :8787 with a FRESH database."""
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

def reg(name):
    s, r = call("POST", "/api/register", {"email": f"{name}@example.com", "password": name + "pass1"})
    check(s == 201, f"register {name} -> {s} {r}")
    return r["token"], r["username"]

def roles(tok, gid):
    s, r = call("GET", f"/api/groups/{gid}/members", token=tok)
    check(s == 200, f"list members -> {s}")
    return {m["username"]: m["role"] for m in r["members"]}

def main():
    ta, alice = reg("alice")
    tb, bob = reg("bob")
    tc, carol = reg("carol")
    td, dave = reg("dave")
    te, eve = reg("eve")
    tf, frank = reg("frank")

    s, r = call("POST", "/api/groups", {"name": "فريق", "members": [bob, carol, dave, eve, frank]}, token=ta)
    check(s == 201, f"alice creates group -> {s} {r}")
    gid = r["id"]
    rr = roles(ta, gid)
    check(rr[alice] == "owner" and rr[bob] == "member", f"creator is owner, others member -> {rr}")

    # owner cannot leave
    s, r = call("POST", f"/api/groups/{gid}/leave", {}, token=ta)
    check(s == 400 and r.get("error") == "owner_cannot_leave", f"owner leave rejected -> {s} {r}")

    # plain member cannot appoint moderator
    s, r = call("POST", f"/api/groups/{gid}/role", {"username": carol, "role": "moderator"}, token=tb)
    check(s == 403 and r.get("error") == "forbidden_role", f"member appoint moderator rejected -> {s} {r}")

    # owner appoints bob deputy (single), carol moderator
    s, r = call("POST", f"/api/groups/{gid}/role", {"username": bob, "role": "deputy"}, token=ta)
    check(s == 200 and r.get("role") == "deputy", f"owner appoints deputy -> {s} {r}")
    s, r = call("POST", f"/api/groups/{gid}/role", {"username": carol, "role": "moderator"}, token=ta)
    check(s == 200, f"owner appoints moderator -> {s} {r}")

    # deputy appoints dave moderator, but cannot transfer ownership
    s, r = call("POST", f"/api/groups/{gid}/role", {"username": dave, "role": "moderator"}, token=tb)
    check(s == 200, f"deputy appoints moderator -> {s} {r}")
    s, r = call("POST", f"/api/groups/{gid}/transfer-owner", {"username": bob}, token=tb)
    check(s == 403 and r.get("error") == "not_group_owner", f"deputy transfer rejected -> {s} {r}")
    s, r = call("POST", f"/api/groups/{gid}/transfer-owner", {"username": alice}, token=tc)
    check(s == 403, f"moderator transfer rejected -> {s} {r}")

    # owner transfers ownership to bob: bob owner, alice becomes deputy
    s, r = call("POST", f"/api/groups/{gid}/transfer-owner", {"username": bob}, token=ta)
    check(s == 200 and r.get("owner") == bob, f"owner transfers ownership -> {s} {r}")
    rr = roles(tb, gid)
    check(rr[bob] == "owner" and rr[alice] == "deputy", f"after transfer bob=owner alice=deputy -> {rr}")

    # new owner appoints carol deputy: previous deputy (alice) demoted to moderator
    s, r = call("POST", f"/api/groups/{gid}/role", {"username": carol, "role": "deputy"}, token=tb)
    check(s == 200, f"new owner appoints deputy -> {s} {r}")
    rr = roles(tb, gid)
    check(rr[carol] == "deputy" and rr[alice] == "moderator", f"single deputy enforced -> {rr}")

    # moderator cannot remove another moderator; deputy can
    s, r = call("POST", f"/api/groups/{gid}/remove-member", {"username": dave}, token=ta)
    check(s == 403, f"moderator removing moderator rejected -> {s} {r}")
    s, r = call("POST", f"/api/groups/{gid}/remove-member", {"username": dave}, token=tc)
    check(s == 200, f"deputy removes moderator -> {s} {r}")

    # moderator removes plain member (eve), member frank cannot delete eve's message
    s, r = call("POST", f"/api/groups/{gid}/messages", {"body": "من eve"}, token=te)
    check(s == 201, f"eve posts -> {s}")
    mid_eve = r["id"]
    s, r = call("POST", f"/api/groups/{gid}/messages/{mid_eve}/delete", {}, token=tf)
    check(s == 403, f"member deletes other's message rejected -> {s} {r}")
    s, r = call("POST", f"/api/groups/{gid}/messages/{mid_eve}/delete", {}, token=ta)
    check(s == 200, f"moderator deletes any message -> {s} {r}")

    s, r = call("POST", f"/api/groups/{gid}/remove-member", {"username": eve}, token=ta)
    check(s == 200, f"moderator removes member -> {s} {r}")

    # member frank leaves; then deputy carol deletes the group
    s, r = call("POST", f"/api/groups/{gid}/leave", {}, token=tf)
    check(s == 200, f"member leaves -> {s} {r}")
    s, r = call("POST", f"/api/groups/{gid}/delete", {}, token=ta)
    check(s == 403, f"moderator delete group rejected -> {s} {r}")
    s, r = call("POST", f"/api/groups/{gid}/delete", {}, token=tc)
    check(s == 200, f"deputy deletes group -> {s} {r}")
    s, r = call("GET", f"/api/groups/{gid}", token=tb)
    check(s == 404, f"group gone -> {s} {r}")

    print("ALL GROUP ROLE TESTS PASSED")

if __name__ == "__main__":
    main()
