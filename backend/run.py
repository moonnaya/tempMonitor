"""Arranca el backend con HTTPS. Uso:  python run.py   (o F5 en VS Code con este archivo)."""

import os
from pathlib import Path

import uvicorn
from dotenv import load_dotenv

os.chdir(Path(__file__).parent)  # las rutas relativas de .env son relativas a backend/
load_dotenv()  # no pisa variables ya definidas (p. ej. las de docker compose)

if __name__ == "__main__":
    certfile, keyfile = os.getenv("SSL_CERTFILE"), os.getenv("SSL_KEYFILE")
    if not (certfile and keyfile):
        raise SystemExit("Faltan SSL_CERTFILE y SSL_KEYFILE en .env (genera los certificados con scripts/gen-certs.sh)")
    uvicorn.run(
        "app.main:create_app",
        factory=True,  # create_app() se llama al arrancar, con el .env ya cargado
        host=os.getenv("HOST", "0.0.0.0"),
        port=int(os.getenv("PORT", "8000")),
        ssl_certfile=certfile,
        ssl_keyfile=keyfile,
        reload=os.getenv("RELOAD", "").lower() in {"1", "true"},
    )
