import json

import pytest

from app.ingest import InvalidMessage, parse_message, parse_status

NOW = 1_766_000_000_000


def payload(**data) -> bytes:
    return json.dumps(data).encode()


def test_parses_all_metrics_and_stamps_receive_time():
    r = parse_message("tempstation/balcon/readings",
                      payload(temperature=21.5, humidity=48, pressure=1013.2), NOW)
    assert r.station_id == "balcon"
    assert r.ts == NOW
    assert r.values == {"temperature": 21.5, "humidity": 48.0, "pressure": 1013.2}


def test_ignores_unknown_and_invalid_values():
    r = parse_message("tempstation/s1/readings",
                      payload(temperature=20, humidity="mucha", pressure=None, foo=1, rssi=True), NOW)
    assert r.values == {"temperature": 20.0}


def test_uses_station_timestamp_only_when_plausible():
    assert parse_message("tempstation/s1/readings", payload(temperature=1, ts=1_766_000_100), NOW).ts == 1_766_000_100_000
    assert parse_message("tempstation/s1/readings", payload(temperature=1, ts=42), NOW).ts == NOW


@pytest.mark.parametrize("topic", ["tempstation/s1", "otra/s1/readings", "tempstation//readings", "tempstation/s1/status", "tempstation/s1/otro"])
def test_rejects_bad_topics(topic):
    with pytest.raises(InvalidMessage):
        parse_message(topic, payload(temperature=1), NOW)


@pytest.mark.parametrize("raw", [b"no json", b"[1,2]", b'{"foo": 1}', b"\xff\xfe"])
def test_rejects_bad_payloads(raw):
    with pytest.raises(InvalidMessage):
        parse_message("tempstation/s1/readings", raw, NOW)


def test_parses_status():
    assert parse_status("tempstation/s1/status", b"online", NOW).online is True
    st = parse_status("tempstation/s1/status", b"offline", NOW)
    assert (st.station_id, st.online, st.ts) == ("s1", False, NOW)
    with pytest.raises(InvalidMessage):
        parse_status("tempstation/s1/status", b"quizas", NOW)
