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
        -dname "CN=localhost, OU=KitsHub, O=KitsHub, L=Local, ST=Local, C=TH"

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
    echo
    echo " [1] Generate Keystore"
    echo " [2] Configure TLS"
    echo " [3] Verify Certificate"
    echo " [4] Enable TLS (generate keystore if missing)"
    echo " [5] Disable TLS"
    echo " [6] Backup Configuration"
    echo " [7] Restore Configuration"
    echo " [8] Remove Keystore"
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
        0) exit 0 ;;
        *) echo "[Error] Invalid option." ;;
    esac

    pause
done