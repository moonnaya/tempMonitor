#!/usr/bin/env bash
# Genera la CA propia y el certificado del servidor (Mosquitto y backend), y copia la CA
# al firmware y a la app. Uso:  ./scripts/gen-certs.sh 192.168.1.100 [otra-ip ...]
#
# - La CA se crea solo la primera vez (certs/ca.key es el secreto más importante: no lo compartas).
# - El certificado del servidor se regenera siempre: vuelve a ejecutarlo si cambia la IP del PC.
#   Al ser la misma CA, NO hace falta reflashear las ESP32 ni reinstalar la app.
set -euo pipefail
cd "$(dirname "$0")/.."

if [ $# -lt 1 ]; then
  echo "Uso: $0 <ip-del-pc> [más ips...]" >&2
  exit 1
fi

export MSYS_NO_PATHCONV=1  # Git Bash: que no convierta "/CN=..." en una ruta de Windows
mkdir -p certs

if [ ! -f certs/ca.key ]; then
  echo "== Creando CA (válida 10 años)"
  openssl req -x509 -newkey rsa:2048 -sha256 -days 3650 -nodes \
    -keyout certs/ca.key -out certs/ca.crt -subj "/CN=TempStation CA"
fi

# Nombres con los que se llega al servidor: las IPs dadas, el anfitrión visto desde el emulador
# Android (10.0.2.2), localhost y los nombres de los servicios en docker-compose.
# Cada IP va también como DNS: mbedTLS de la ESP32 compara el host como texto.
SAN="DNS:localhost,IP:127.0.0.1,IP:10.0.2.2,DNS:mosquitto,DNS:backend"
for ip in "$@"; do SAN="$SAN,IP:$ip,DNS:$ip"; done

echo "== Creando certificado del servidor para: $SAN"
openssl req -newkey rsa:2048 -sha256 -nodes \
  -keyout certs/server.key -out certs/server.csr -subj "/CN=$1"
printf "subjectAltName=%s\nextendedKeyUsage=serverAuth\nbasicConstraints=CA:FALSE\n" "$SAN" > certs/server.ext
openssl x509 -req -sha256 -days 825 -in certs/server.csr \
  -CA certs/ca.crt -CAkey certs/ca.key -CAcreateserial -out certs/server.crt -extfile certs/server.ext
rm -f certs/server.csr certs/server.ext

echo "== Copiando la CA al firmware y a la app"
{
  echo "// Generado por scripts/gen-certs.sh: CA con la que la ESP32 valida al broker."
  echo "#pragma once"
  echo "static const char CA_CERT[] = R\"PEM("
  cat certs/ca.crt
  echo ")PEM\";"
} > firmware/include/ca_cert.h
mkdir -p android/app/src/main/res/raw
cp certs/ca.crt android/app/src/main/res/raw/tempstation_ca.crt

openssl verify -CAfile certs/ca.crt certs/server.crt
echo "Listo."
