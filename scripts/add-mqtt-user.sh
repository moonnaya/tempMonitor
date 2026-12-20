#!/usr/bin/env bash
# Crea (o cambia la contraseña de) un usuario de Mosquitto y la imprime.
#   ./scripts/add-mqtt-user.sh backend        -> usuario del backend
#   ./scripts/add-mqtt-user.sh esp32-7c9ebd4a12f0 -> una ESP32: el usuario ES su ID (se imprime al arrancar)
# La ACL (mosquitto/acl) solo deja a cada placa publicar en tempstation/<su usuario>/...
# Después: docker compose restart mosquitto
set -euo pipefail
cd "$(dirname "$0")/.."
[ $# -eq 1 ] || { echo "Uso: $0 <usuario>" >&2; exit 1; }

user="$1"
pass="$(openssl rand -base64 18 | tr -d '/+=')"
touch mosquitto/passwd
export MSYS_NO_PATHCONV=1
dir="$(cd mosquitto && (pwd -W 2>/dev/null || pwd))"
docker run --rm -v "$dir:/m" eclipse-mosquitto:2 mosquitto_passwd -b /m/passwd "$user" "$pass"
echo "Usuario: $user"
echo "Contraseña: $pass"
