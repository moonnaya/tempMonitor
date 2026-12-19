"""Clientes WebSocket conectados que reciben cada lectura nueva."""

import logging

from fastapi import WebSocket

log = logging.getLogger(__name__)


class ReadingHub:
    def __init__(self) -> None:
        self._clients: set[WebSocket] = set()

    async def connect(self, ws: WebSocket) -> None:
        await ws.accept()
        self._clients.add(ws)

    def disconnect(self, ws: WebSocket) -> None:
        self._clients.discard(ws)

    async def broadcast(self, message: dict) -> None:
        for ws in list(self._clients):
            try:
                await ws.send_json(message)
            except Exception:  # cliente caído: se quita y se sigue con el resto
                log.info("WebSocket cerrado, se elimina")
                self.disconnect(ws)
