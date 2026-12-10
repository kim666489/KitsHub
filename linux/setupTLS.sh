#!/bin/bash

set -Eeuo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
CONFIG="$ROOT/config"
KEYSTORE="$CONFIG/web-keystore.p12"
BACKUP="$CONFIG/backup"

mkdir -p "$CONFIG" "$BACKUP"

# --------------------------------------------------
# Helpers
# --------------------------------------------------

pause() {
    echo
    read -rp "Press Enter to continue..."
}

lan_ipv4_addresses() {
    local address
    for address in $(hostname -I 2>/dev/null || true); do
        if [[ "$address" =~ ^([0-9]{1,3}\.){3}[0-9]{1,3}$ && "$address" != 127.* ]]; then
            printf '%s\n' "$address"
        fi
    done
}

show_lan_access() {
    local port
    port="$(python3 - "$CONFIG/config.json" <<'PY'
import json
import sys

with open(sys.argv[1], encoding="utf-8") as config_file:
    config = json.load(config_file)
print(config.get("webPort", 8080))
PY
)"

    local address
    while IFS= read -r address; do
        [ -n "$address" ] && echo "[Info] LAN URL: https://$address:$port"
    done < <(lan_ipv4_addresses)

    echo "[Info] If LAN clients time out, allow inbound TCP port $port in the Debian firewall."
}

configure_tcp_bind() {
    echo
    echo "=== Configure KitsServer TCP Bind ==="
    echo " [1] Listen on all interfaces (LAN/Internet)"
    echo " [2] Listen on this device only"
    echo
    read -rp "Select > " choice

    local host
    case "$choice" in
        1) host="0.0.0.0" ;;
        2) host="127.0.0.1" ;;
        *) echo "[Error] Invalid selection."; return 1 ;;
    esac

    backup_config
    python3 - "$CONFIG/config.json" "$host" <<'PY'
import json
import os
import sys
import tempfile

path, host = sys.argv[1:]
with open(path, encoding="utf-8") as config_file:
    config = json.load(config_file)
if not isinstance(config, dict):
    raise SystemExit("Config root must be a JSON object")
config["serverHost"] = host
directory = os.path.dirname(path)
fd, temporary_path = tempfile.mkstemp(dir=directory)
try:
    with os.fdopen(fd, "w", encoding="utf-8") as config_file:
        json.dump(config, config_file, indent=4, ensure_ascii=False)
        config_file.write("\n")
    os.chmod(temporary_path, 0o600)
    os.replace(temporary_path, path)
except BaseException:
    if os.path.exists(temporary_path):
        os.unlink(temporary_path)
    raise
PY
    chmod 600 "$CONFIG/config.json"

    local port
    port="$(python3 - "$CONFIG/config.json" <<'PY'
import json
import sys

with open(sys.argv[1], encoding="utf-8") as config_file:
    print(json.load(config_file).get("serverPort", 6000))
PY
)"
    echo "[Success] KitsServer will bind to $host:$port after restart."
    echo "[Info] Remote clients must set targetHost to this NAS address."
    echo "[Info] Allow inbound TCP port $port in the firewall/router only for intended clients."
}

backup_config() {
    local FILE="$CONFIG/config.json"

    if [ -f "$FILE" ]; then
        cp "$FILE" "$BACKUP/config-$(date +%Y%m%d-%H%M%S).json"
    fi
}

update_config() {
    local ENABLE="$1"
    local STORE="$2"
    local PASS="$3"

    python3 - "$CONFIG/config.json" "$ENABLE" "$STORE" "$PASS" <<'PY'
import json
import os
import sys
import tempfile

path, enabled, store, password = sys.argv[1:]

data = {}

if os.path.isfile(path):
    with open(path, encoding="utf-8") as f:
        data = json.load(f)

if not isinstance(data, dict):
    raise SystemExit("Config root must be a JSON object")

data["webTlsEnabled"] = enabled.lower() == "true"
data["webHost"] = "0.0.0.0" if enabled.lower() == "true" else "127.0.0.1"

if enabled.lower() == "true":
    data["webKeyStore"] = store
    data["webKeyStorePassword"] = password
else:
    data.pop("webKeyStore", None)
    data.pop("webKeyStorePassword", None)

directory = os.path.dirname(path)
fd, temp = tempfile.mkstemp(dir=directory)

try:
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        json.dump(data, f, indent=4, ensure_ascii=False)
        f.write("\n")

    os.chmod(temp, 0o600)
    os.replace(temp, path)
except BaseException:
    if os.path.exists(temp):
        os.unlink(temp)
    raise
PY

    chmod 600 "$CONFIG/config.json"
}

generate_keystore() {
    echo
    echo "=== Generate Keystore ==="

    if [ -f "$KEYSTORE" ]; then
        read -rp "Overwrite existing Keystore? (y/N): " confirm
        [[ "$confirm" =~ ^[Yy]$ ]] || return
    fi

    read -rsp "New Keystore Password: " PASS
    echo

    if [ "${#PASS}" -lt 6 ]; then
        echo "[Error] Password too short."
        return 1
    fi

    create_keystore "$PASS"

    echo "[Success] Keystore generated."
}

create_keystore() {
    local PASS="$1"
    local TEMP="$CONFIG/web-keystore.tmp.p12"
    local SAN="DNS:localhost,IP:127.0.0.1"
    local address
    while IFS= read -r address; do
        [ -n "$address" ] && SAN+=",IP:$address"
    done < <(lan_ipv4_addresses)

    rm -f "$TEMP"

    keytool -genkeypair \
        -alias kitshub \
        -keyalg RSA \
        -keysize 2048 \
        -validity 365 \
        -storetype PKCS12 \
        -keystore "$TEMP" \
        -storepass "$PASS" \
        -keypass "$PASS" \
        -dname "CN=KitsHub, OU=KitsHub, O=KitsHub, L=Local, ST=Local, C=TH" \
        -ext "SAN=$SAN"

    chmod 600 "$TEMP"
    mv -f "$TEMP" "$KEYSTORE"
}

configure_tls() {
    echo
    echo "=== Configure TLS ==="

    if [ ! -f "$KEYSTORE" ]; then
        echo "[Error] Keystore not found. Generate it first."
        return 1
    fi

    read -rsp "Keystore Password: " PASS
    echo

    keytool -list \
        -storetype PKCS12 \
        -keystore "$KEYSTORE" \
        -storepass "$PASS" >/dev/null || {
            echo "[Error] Invalid Keystore password."
            return 1
        }

    backup_config

    update_config true "config/web-keystore.p12" "$PASS"

    echo "[Success] TLS configuration updated."
    show_lan_access
}

enable_tls() {
    if [ -f "$KEYSTORE" ]; then
        configure_tls
        return
    fi

    echo
    echo "[Info] No keystore found; generating one before enabling TLS."
    read -rsp "New Keystore Password: " PASS
    echo

    if [ "${#PASS}" -lt 6 ]; then
        echo "[Error] Password too short."
        return 1
    fi

    create_keystore "$PASS"
    backup_config
    update_config true "config/web-keystore.p12" "$PASS"
    echo "[Success] Keystore generated and TLS enabled."
    show_lan_access
}

verify_keystore() {
    echo
    echo "=== Verify Keystore ==="

    [ -f "$KEYSTORE" ] || {
        echo "[Error] Keystore not found."
        return 1
    }

    keytool -list -v \
        -storetype PKCS12 \
        -keystore "$KEYSTORE"
}

disable_tls() {
    echo
    read -rp "Disable TLS in KitsHub? (y/N): " confirm
    [[ "$confirm" =~ ^[Yy]$ ]] || return

    backup_config
    update_config false "" ""

    echo "[Success] TLS disabled."
    echo "[Info] Keystore was preserved."
}

remove_keystore() {
    echo
    read -rp "Permanently delete Keystore? (y/N): " confirm
    [[ "$confirm" =~ ^[Yy]$ ]] || return

    rm -f "$KEYSTORE"
    echo "[Success] Keystore deleted."
}

backup_all() {
    local DEST="$BACKUP/manual-$(date +%Y%m%d-%H%M%S)"
    mkdir -p "$DEST"

    [ -f "$CONFIG/config.json" ] && cp "$CONFIG/config.json" "$DEST/"
    [ -f "$KEYSTORE" ] && cp "$KEYSTORE" "$DEST/"

    chmod -R go-rwx "$DEST"

    echo "[Success] Backup: $DEST"
}

restore_config() {
    echo
    echo "=== Restore Configuration ==="

    local -a FILES=("$BACKUP"/config-*.json)

    if [ ! -e "${FILES[0]}" ]; then
        echo "[Info] No backups found."
        return
    fi

    select FILE in "${FILES[@]}"; do
        [ -n "${FILE:-}" ] || return

        python3 -m json.tool "$FILE" >/dev/null || {
            echo "[Error] Invalid JSON."
            return 1
        }

        backup_config
        cp "$FILE" "$CONFIG/config.json"
        chmod 600 "$CONFIG/config.json"

        echo "[Success] Configuration restored."
        break
    done
}

# --------------------------------------------------
# Main
# --------------------------------------------------

while true; do
    echo "================================"
    echo "       KitsHub TLS Manager"
    echo "================================"
    echo
    if [ -f "$KEYSTORE" ]; then
        echo " Keystore: present"
    else
        echo " Keystore: missing (option 4 can generate it)"
    fi
    if [ -f "$CONFIG/config.json" ]; then
        server_host="$(python3 - "$CONFIG/config.json" <<'PY'
import json
import sys

with open(sys.argv[1], encoding="utf-8") as config_file:
    print(json.load(config_file).get("serverHost", "127.0.0.1"))
PY
)"
        echo " KitsServer TCP bind: $server_host"
    fi
    echo
    echo " [1] Generate Keystore"
    echo " [2] Configure TLS"
    echo " [3] Verify Certificate"
    echo " [4] Enable TLS (generate keystore if missing)"
    echo " [5] Disable TLS"
    echo " [6] Backup Configuration"
    echo " [7] Restore Configuration"
    echo " [8] Remove Keystore"
    echo " [9] Configure KitsServer TCP bind"
    echo " [0] Exit"
    echo

    read -rp "Select > " OPTION

    case "$OPTION" in
        1) generate_keystore ;;
        2) configure_tls ;;
        3) verify_keystore ;;
        4) enable_tls ;;
        5) disable_tls ;;
        6) backup_all ;;
        7) restore_config ;;
        8) remove_keystore ;;
        9) configure_tcp_bind ;;
        0) exit 0 ;;
        *) echo "[Error] Invalid option." ;;
    esac

    pause
done