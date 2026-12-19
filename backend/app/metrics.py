"""Medidas que conoce el sistema. Cualquier otra clave del payload se ignora."""

METRICS: dict[str, dict[str, str]] = {
    "temperature": {"label": "Temperatura", "unit": "°C"},
    "humidity": {"label": "Humedad", "unit": "%"},
    "pressure": {"label": "Presión", "unit": "hPa"},
}
