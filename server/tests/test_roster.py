"""The phone's roster (which bases exist, which packs it still has): uploaded with the
config push, mirrored on /web/bases, and used to show a base with no packs and to hide
packs the phone has removed."""

import json
import secrets
import time

from app.auth.api_key import hash_key
from app.db import queries as q
from tests.identities import VIEWER_H as USER
from tests.test_alert_config import _cfg, _enroll_device, _keypair, _token

A = "C8:47:80:15:67:44"   # 2012 · A
B = "C8:47:80:15:62:1B"   # 2012 · B
G = "C8:47:80:15:07:DE"   # 2024 · A, given away
H = "C8:47:80:15:25:01"   # 2024 · B, given away
GROUPS = [{"id": "2012", "name": "2012"}, {"id": "2024", "name": "2024"}]


async def _seed(conn, device_id: str, now_ms: int):
    """2012 A+B reporting now; the two 2024 packs last heard four weeks ago."""
    old = now_ms - 28 * 86_400_000
    await q.upsert_battery(conn, A, "R-12100", "2012 · A", "2012", now_ms)
    await q.upsert_battery(conn, B, "R-12100", "2012 · B", "2012", now_ms)
    await q.upsert_battery(conn, G, "R-12100", "2024 · A", "2024", old)
    await q.upsert_battery(conn, H, "R-12100", "2024 · B", "2024", old)
    await q.insert_samples(conn, [
        q.sample_row(device_id, A, {"ts_ms": now_ms - 2_000, "soc": 72.0, "current_a": 0.0}),
        q.sample_row(device_id, B, {"ts_ms": now_ms - 3_000, "soc": 74.0, "current_a": 0.0}),
        q.sample_row(device_id, G, {"ts_ms": old, "soc": 56.0, "current_a": 0.0}),
        q.sample_row(device_id, H, {"ts_ms": old, "soc": 99.0, "current_a": 0.0}),
    ])


async def _push(client, priv, device_id, **extra):
    body = json.dumps(_cfg(**extra)).encode()
    return await client.post("/api/v1/config", content=body,
                             headers={"Authorization": f"Bearer {_token(priv, device_id, body)}"})


async def _key(conn) -> str:
    key = secrets.token_urlsafe(32)
    await q.create_api_key(conn, "t", hash_key(key))
    return key


def _addrs(rows):
    return sorted(r["address"] for r in rows)


# --- the upload and its mirror ----------------------------------------------------------


async def test_no_roster_means_no_bases(client):
    r = await client.get("/web/bases", headers=USER)
    assert r.status_code == 200
    assert r.json() == {"bases": [], "updated_at_ms": 0, "daily_driver": None}


async def test_bases_need_a_viewer(client):
    assert (await client.get("/web/bases")).status_code == 401


async def test_config_push_stores_the_roster(app, client):
    priv, spki = _keypair()
    device_id = await _enroll_device(app, spki)
    r = await _push(client, priv, device_id, updated_at_ms=5000,
                    roster={"groups": GROUPS, "batteries": [A, B]})
    assert r.status_code == 200
    r = await client.get("/web/bases", headers=USER)
    assert r.json() == {"bases": GROUPS, "updated_at_ms": 5000, "daily_driver": None}


async def test_an_older_roster_never_replaces_a_newer_one(app, client):
    priv, spki = _keypair()
    device_id = await _enroll_device(app, spki)
    await _push(client, priv, device_id, updated_at_ms=5000,
                roster={"groups": GROUPS, "batteries": [A, B]})
    await _push(client, priv, device_id, updated_at_ms=4000,
                roster={"groups": GROUPS[:1], "batteries": [A]})
    r = await client.get("/web/bases", headers=USER)
    assert r.json() == {"bases": GROUPS, "updated_at_ms": 5000, "daily_driver": None}


async def test_a_push_without_a_roster_leaves_it_alone(app, client):
    priv, spki = _keypair()
    device_id = await _enroll_device(app, spki)
    await _push(client, priv, device_id, updated_at_ms=5000,
                roster={"groups": GROUPS, "batteries": [A, B]})
    assert (await _push(client, priv, device_id, updated_at_ms=6000)).status_code == 200
    r = await client.get("/web/bases", headers=USER)
    assert r.json() == {"bases": GROUPS, "updated_at_ms": 5000, "daily_driver": None}


async def test_a_malformed_roster_is_ignored_and_the_push_still_succeeds(app, client):
    priv, spki = _keypair()
    device_id = await _enroll_device(app, spki)
    for bad in ("nope", {"groups": "x", "batteries": []}, {"groups": [{"id": 7}], "batteries": []},
                {"groups": GROUPS, "batteries": ["has space"]}, {"groups": GROUPS},
                {"groups": [{"id": "a\x00b", "name": "n"}], "batteries": []},
                {"groups": GROUPS + GROUPS, "batteries": [A]}):
        r = await _push(client, priv, device_id, seize_soc=20, roster=bad)
        assert r.status_code == 200, bad
    assert (await client.get("/web/bases", headers=USER)).json()["bases"] == []
    # the rest of the body was still applied
    assert (await client.get("/web/alert-config", headers=USER)).json()["seize_soc"] == 20


# --- hiding packs the phone removed -----------------------------------------------------


async def test_without_a_roster_every_pack_shows(app, client):
    now_ms = int(time.time() * 1000)
    priv, spki = _keypair()
    device_id = await _enroll_device(app, spki)
    async with app.state.pool.acquire() as conn:
        await _seed(conn, device_id, now_ms)
    r = await client.get("/web/fleet", headers=USER)
    assert _addrs(r.json()["fleet"]) == sorted([A, B, G, H])


async def test_a_pack_the_phone_removed_is_hidden(app, client):
    now_ms = int(time.time() * 1000)
    priv, spki = _keypair()
    device_id = await _enroll_device(app, spki)
    async with app.state.pool.acquire() as conn:
        await _seed(conn, device_id, now_ms)
    await _push(client, priv, device_id, updated_at_ms=now_ms,
                roster={"groups": GROUPS, "batteries": [A, B]})
    r = await client.get("/web/fleet", headers=USER)
    assert _addrs(r.json()["fleet"]) == sorted([A, B])


async def test_roster_addresses_match_whatever_their_case(app, client):
    now_ms = int(time.time() * 1000)
    priv, spki = _keypair()
    device_id = await _enroll_device(app, spki)
    async with app.state.pool.acquire() as conn:
        await _seed(conn, device_id, now_ms)
    await _push(client, priv, device_id, updated_at_ms=now_ms,
                roster={"groups": GROUPS, "batteries": [A.lower(), B.lower(), G.lower()]})
    r = await client.get("/web/fleet", headers=USER)
    assert _addrs(r.json()["fleet"]) == sorted([A, B, G])


async def test_a_pack_that_reports_after_the_roster_is_never_hidden(app, client):
    # Live data outranks the roster: whatever the list says, a pack still uploading shows.
    now_ms = int(time.time() * 1000)
    priv, spki = _keypair()
    device_id = await _enroll_device(app, spki)
    async with app.state.pool.acquire() as conn:
        await _seed(conn, device_id, now_ms)
    await _push(client, priv, device_id, updated_at_ms=now_ms - 60_000,
                roster={"groups": GROUPS, "batteries": []})
    r = await client.get("/web/fleet", headers=USER)
    assert _addrs(r.json()["fleet"]) == sorted([A, B])


# --- the widget feed --------------------------------------------------------------------


async def test_groups_feed_lists_a_base_with_no_packs(app, client):
    now_ms = int(time.time() * 1000)
    priv, spki = _keypair()
    device_id = await _enroll_device(app, spki)
    async with app.state.pool.acquire() as conn:
        await _seed(conn, device_id, now_ms)
        key = await _key(conn)
    await _push(client, priv, device_id, updated_at_ms=now_ms,
                roster={"groups": GROUPS, "batteries": [A, B]})
    r = await client.get("/api/v1/groups", headers={"X-API-Key": key})
    groups = r.json()["groups"]
    assert [g["id"] for g in groups] == ["2012", "2024"]
    assert groups[0]["empty"] is False and len(groups[0]["packs"]) == 2
    assert groups[1] == {"id": "2024", "label": "Base 2024", "status": "offline",
                         "eta_full_min": None, "recharge_by_ms": None, "connected": False,
                         "last_seen_ms": None, "packs": [], "empty": True, "daily_driver": False}


async def test_groups_feed_without_a_roster_is_unchanged_but_for_the_flag(app, client):
    now_ms = int(time.time() * 1000)
    priv, spki = _keypair()
    device_id = await _enroll_device(app, spki)
    async with app.state.pool.acquire() as conn:
        await _seed(conn, device_id, now_ms)
        key = await _key(conn)
    r = await client.get("/api/v1/groups", headers={"X-API-Key": key})
    groups = r.json()["groups"]
    assert [(g["id"], g["empty"], len(g["packs"])) for g in groups] == [
        ("2012", False, 2), ("2024", False, 2)]
