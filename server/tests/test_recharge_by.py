"""The phone's "recharge by" date for a parked pack (recharge_by_ms on a sample) and the
phone's daily driver (daily_driver on the roster): stored, mirrored to the WebUI and the
widget feed."""

import json
import time

from app.db import queries as q
from app.models import SampleIn, valid_roster
from tests.identities import VIEWER_H as USER
from tests.test_api_widget import A, B, C, DEV, HDR, _device, _mint
from tests.test_ingest_jwt import _ingest_one
from tests.test_roster import GROUPS, _push
from tests.test_alert_config import _enroll_device, _keypair

BY = 1_800_000_000_000   # 2027-01-15
D = "C8:47:80:15:25:9A"   # 2016 · B


# --- recharge_by_ms on a sample ---------------------------------------------------------


async def test_ingest_stores_recharge_by_and_fleet_returns_it(app, client):
    await _ingest_one(app, client, {
        "ts_ms": int(time.time() * 1000), "address": A, "soc": 96.0, "recharge_by_ms": BY}, 41)
    async with app.state.pool.acquire() as conn:
        assert await conn.fetchval("SELECT recharge_by_ms FROM samples") == BY
        fleet = await q.fleet_snapshot(conn)
    assert fleet[0]["recharge_by_ms"] == BY


def test_an_implausible_recharge_by_costs_only_itself():
    for bad in (-5, 0, 4_102_444_800_000, 10**30):
        s = SampleIn.model_validate({"ts_ms": 1, "address": A, "soc": 50.0, "recharge_by_ms": bad})
        assert s.recharge_by_ms is None and s.soc == 50.0
    assert SampleIn.model_validate({"ts_ms": 1, "address": A}).recharge_by_ms is None


async def _spare_base(app, c: dict, d: dict, d_age_ms: int = 1_000) -> str:
    """Base 2016 with its two packs' latest samples; returns an API key."""
    now_ms = int(time.time() * 1000)
    async with app.state.pool.acquire() as conn:
        key = await _mint(conn)
        await _device(conn)
        await q.upsert_battery(conn, C, "R-12100", "2016 · A", "2016", now_ms)
        await q.upsert_battery(conn, D, "R-12100", "2016 · B", "2016", now_ms)
        await q.insert_samples(conn, [
            q.sample_row(DEV, C, {"ts_ms": now_ms - 1_000, "soc": 96.0, "current_a": 0.0, **c}),
            q.sample_row(DEV, D, {"ts_ms": now_ms - d_age_ms, "soc": 97.0, "current_a": 0.0, **d}),
        ])
    return key


async def test_groups_feed_carries_recharge_by_per_pack_and_the_earliest_per_base(app, client):
    key = await _spare_base(app, {"recharge_by_ms": BY + 86_400_000}, {"recharge_by_ms": BY})
    g = (await client.get("/api/v1/groups", headers={HDR: key})).json()["groups"][0]
    assert [p["recharge_by_ms"] for p in g["packs"]] == [BY + 86_400_000, BY]
    assert g["recharge_by_ms"] == BY


async def test_a_pack_out_of_range_still_counts_towards_the_base_recharge_by(app, client):
    # A parked base the phone is away from still needs its charge: last known counts.
    key = await _spare_base(app, {"recharge_by_ms": BY + 86_400_000}, {"recharge_by_ms": BY},
                            d_age_ms=3 * 86_400_000)
    g = (await client.get("/api/v1/groups", headers={HDR: key})).json()["groups"][0]
    assert g["connected"] is True and g["packs"][1]["connected"] is False
    assert g["recharge_by_ms"] == BY


async def test_a_base_with_no_recharge_by_has_none(app, client):
    key = await _spare_base(app, {}, {})
    g = (await client.get("/api/v1/groups", headers={HDR: key})).json()["groups"][0]
    assert g["recharge_by_ms"] is None
    assert [p["recharge_by_ms"] for p in g["packs"]] == [None, None]


# --- the daily driver on the roster -----------------------------------------------------


def test_roster_daily_driver_must_name_one_of_its_groups():
    base = {"groups": GROUPS, "batteries": [A]}
    assert valid_roster({**base, "daily_driver": "2024"})[2] == "2024"
    assert valid_roster(base)[2] is None
    # An unusable daily driver costs only itself, never the roster.
    for bad in ("2016", "", 7, None, ["2012"], "a\x00b"):
        groups, addresses, daily = valid_roster({**base, "daily_driver": bad})
        assert daily is None and len(groups) == 2 and addresses == [A]


async def test_bases_mirror_the_daily_driver(app, client):
    assert (await client.get("/web/bases", headers=USER)).json()["daily_driver"] is None
    priv, spki = _keypair()
    device_id = await _enroll_device(app, spki)
    await _push(client, priv, device_id, updated_at_ms=5000,
                roster={"groups": GROUPS, "batteries": [A, B], "daily_driver": "2024"})
    assert (await client.get("/web/bases", headers=USER)).json() == {
        "bases": GROUPS, "updated_at_ms": 5000, "daily_driver": "2024"}
    # A later roster without one (an older app) clears it rather than keeping a stale one.
    await _push(client, priv, device_id, updated_at_ms=6000,
                roster={"groups": GROUPS, "batteries": [A, B]})
    assert (await client.get("/web/bases", headers=USER)).json()["daily_driver"] is None


async def _two_bases(app) -> tuple[str, int]:
    now_ms = int(time.time() * 1000)
    async with app.state.pool.acquire() as conn:
        key = await _mint(conn)
        await _device(conn)
        await q.upsert_battery(conn, A, "R-12100", "2012 · A", "2012", now_ms)
        await q.upsert_battery(conn, C, "R-12100", "2016 · A", "2016", now_ms)
        await q.insert_samples(conn, [
            q.sample_row(DEV, A, {"ts_ms": now_ms - 1_000, "soc": 80.0, "current_a": 0.0}),
            q.sample_row(DEV, C, {"ts_ms": now_ms - 1_000, "soc": 90.0, "current_a": 0.0}),
        ])
    return key, now_ms


async def test_groups_feed_leads_with_the_phones_daily_driver(app, client):
    key, now_ms = await _two_bases(app)
    priv, spki = _keypair()
    device_id = await _enroll_device(app, spki)
    await _push(client, priv, device_id, updated_at_ms=now_ms - 60_000, roster={
        "groups": [{"id": "2012", "name": "2012"}, {"id": "2016", "name": "2016"}],
        "batteries": [A, C], "daily_driver": "2016"})
    groups = (await client.get("/api/v1/groups", headers={HDR: key})).json()["groups"]
    assert [(g["id"], g["daily_driver"]) for g in groups] == [("2016", True), ("2012", False)]


async def test_groups_feed_without_a_daily_driver_keeps_2012_first(app, client):
    key, _ = await _two_bases(app)
    groups = (await client.get("/api/v1/groups", headers={HDR: key})).json()["groups"]
    assert [(g["id"], g["daily_driver"]) for g in groups] == [("2012", True), ("2016", False)]
