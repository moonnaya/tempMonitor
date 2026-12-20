import json

import pytest

from app.ingest import InvalidMessage, parse_message, parse_status

NOW = 1_766_000_000_000
DEV = "esp32-7c9ebd4a12f0"
TOPIC = f"tempstation/{DEV}/readings"


def payload(values=None, **extra) -> bytes:
    data = {"deviceId": DEV, "sensorId": "i2c0", "values": values if values is not None else {"temperature": 21.5}}
    data.update(extra)
    return json.dumps(data).encode()


def test_parses_reading_with_ids_and_names():
    r = parse_message(TOPIC, payload({"temperature": 21.5, "humidity": 48, "pressure": 1013.2},
                                     deviceName=" salon ", sensorName="ventana"), NOW)
    assert (r.device_id, r.sensor_id, r.ts) == (DEV, "i2c0", NOW)
    assert r.values == {"temperature": 21.5, "humidity": 48.0, "pressure": 1013.2}
    assert (r.device_name, r.sensor_name) == ("salon", "ventana")


def test_names_are_optional_and_sanitized():
    r = parse_message(TOPIC, payload(deviceName="", sensorName=42), NOW)
    assert (r.device_name, r.sensor_name) == (None, None)
    assert len(parse_message(TOPIC, payload(deviceName="x" * 200), NOW).device_name) == 64


def test_ignores_unknown_and_invalid_values():
    r = parse_message(TOPIC, payload({"temperature": 20, "humidity": "mucha", "pressure": None, "rssi": True}), NOW)
    assert r.values == {"temperature": 20.0}


def test_uses_station_timestamp_only_when_plausible():
    assert parse_message(TOPIC, payload(ts=1_766_000_100), NOW).ts == 1_766_000_100_000
    assert parse_message(TOPIC, payload(ts=42), NOW).ts == NOW


def test_rejects_device_id_that_does_not_match_topic():
    # Una placa (que solo puede publicar en su topic) intentando enviar datos como otra.
    with pytest.raises(InvalidMessage, match="no coincide"):
        parse_message(TOPIC, payload(deviceId="esp32-otra"), NOW)
    with pytest.raises(InvalidMessage, match="no coincide"):
        parse_message(TOPIC, json.dumps({"sensorId": "i2c0", "values": {"temperature": 1}}).encode(), NOW)


@pytest.mark.parametrize("sensor_id", [None, "", 7, "con espacio", "x" * 65, "a/b"])
def test_rejects_bad_sensor_id(sensor_id):
    with pytest.raises(InvalidMessage, match="sensorId"):
        parse_message(TOPIC, payload(sensorId=sensor_id), NOW)


def test_rejects_old_format_without_values_object():
    with pytest.raises(InvalidMessage, match="values"):
        parse_message(TOPIC, json.dumps({"deviceId": DEV, "sensorId": "i2c0", "temperature": 21}).encode(), NOW)


@pytest.mark.parametrize("topic", ["tempstation/s1", "otra/s1/readings", "tempstation//readings",
                                   f"tempstation/{DEV}/status", f"tempstation/{DEV}/otro"])
def test_rejects_bad_topics(topic):
    with pytest.raises(InvalidMessage):
        parse_message(topic, payload(), NOW)


@pytest.mark.parametrize("raw", [b"no json", b"[1,2]", b"\xff\xfe"])
def test_rejects_bad_payloads(raw):
    with pytest.raises(InvalidMessage):
        parse_message(TOPIC, raw, NOW)


def test_parses_status():
    assert parse_status(f"tempstation/{DEV}/status", b"online", NOW).online is True
    st = parse_status(f"tempstation/{DEV}/status", b"offline", NOW)
    assert (st.device_id, st.online, st.ts) == (DEV, False, NOW)
    with pytest.raises(InvalidMessage):
        parse_status(f"tempstation/{DEV}/status", b"quizas", NOW)
