#!/usr/bin/env bash
# KitsHub control panel (interactive CLI)
# วางไว้ที่ root ของโปรเจกต์ แล้วรัน: bash kitsmenu.sh

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$DIR" || exit 1

CFG="$DIR/config/config.json"
PIDFILE="$DIR/kits.pid"
LOG="$DIR/kits.log"
CP="./bin:./libs"
JAVA_OPTS="-Dfile.encoding=UTF-8"
SERVICE_NAME="kitshub"

# Ctrl+C ไม่ปิดเมนู (ใช้ออกจาก tail -f ได้)
trap ':' INT

# ---------- สี ----------
if [ -t 1 ]; then
  R=$'\e[31m'; G=$'\e[32m'; Y=$'\e[33m'; B=$'\e[34m'; C=$'\e[36m'
  BD=$'\e[1m'; DM=$'\e[2m'; N=$'\e[0m'
else
  R=""; G=""; Y=""; B=""; C=""; BD=""; DM=""; N=""
fi

ok()   { echo "${G}✔${N} $*"; }
err()  { echo "${R}✘${N} $*"; }
warn() { echo "${Y}!${N} $*"; }
info() { echo "${C}•${N} $*"; }
pause() { echo; read -rsn1 -p "${DM}กดปุ่มใดก็ได้เพื่อกลับเมนู...${N}"; echo; }

# ---------- config ----------
cfg_get() {
  [ -f "$CFG" ] || return
  sed -nE 's/.*"'"$1"'"[[:space:]]*:[[:space:]]*"?([^",}]*)"?.*/\1/p' "$CFG" | head -1
}

server_port() { local p; p="$(cfg_get serverPort)"; echo "${p:-6000}"; }
web_port()    { local p; p="$(cfg_get webPort)";    echo "${p:-8080}"; }
local_ip()    { hostname -I 2>/dev/null | awk '{print $1}'; }

port_listening() { ss -tln 2>/dev/null | awk '{print $4}' | grep -qE "[:.]$1$"; }
pid_on_port() {
  ss -tlnp 2>/dev/null | grep -E "[:.]$1[[:space:]]" | grep -oP 'pid=\K[0-9]+' | head -1
}

pidfile_alive() { [ -f "$PIDFILE" ] && kill -0 "$(cat "$PIDFILE")" 2>/dev/null; }

server_running() { pidfile_alive || port_listening "$(server_port)"; }

# ---------- หัวเมนู ----------
header() {
  clear
  local sp wp ip state
  sp="$(server_port)"; wp="$(web_port)"; ip="$(local_ip)"
  if server_running; then
    local pid; pid="$(pidfile_alive && cat "$PIDFILE" || pid_on_port "$sp")"
    state="${G}● RUNNING${N} ${DM}(PID ${pid:-?})${N}"
  else
    state="${R}○ STOPPED${N}"
  fi
  local tls; tls="$(cfg_get webTlsEnabled)"
  local scheme="http"; [ "$tls" = "true" ] && scheme="https"

  echo "${B}╔══════════════════════════════════════════════════╗${N}"
  echo "${B}║${N}  ${BD}KitsHub Control Panel${N}                             ${B}║${N}"
  echo "${B}╚══════════════════════════════════════════════════╝${N}"
  echo " Status : $state"
  echo " TCP    : ${ip:-?}:${sp}   $(port_listening "$sp" && echo "${G}open${N}" || echo "${R}closed${N}")"
  echo " Web    : ${scheme}://${ip:-?}:${wp}   $(port_listening "$wp" && echo "${G}open${N}" || echo "${R}closed${N}")"
  echo
}

# ---------- เซิร์ฟเวอร์ ----------
do_build() {
  info "กำลัง build..."
  if make build mode=linux; then ok "build สำเร็จ"; else err "build ล้มเหลว"; fi
}

do_start() {
  if server_running; then warn "server รันอยู่แล้ว"; return; fi
  if [ ! -f "$CFG" ]; then
    err "ไม่พบ config/config.json (คัดลอกจาก config.example.json ก่อน)"; return
  fi
  if [ ! -f "bin/Main.class" ]; then
    warn "ยังไม่ได้ build"; do_build
  fi
  nohup java $JAVA_OPTS -cp "$CP" Main server >> "$LOG" 2>&1 &
  echo $! > "$PIDFILE"
  info "กำลังเริ่ม..."
  sleep 2
  if pidfile_alive; then
    ok "เริ่มแล้ว (PID $(cat "$PIDFILE"))"
  else
    err "เริ่มไม่สำเร็จ ดู log ด้านล่าง"; rm -f "$PIDFILE"
    echo "${DM}----------------------------------------${N}"
    tail -n 15 "$LOG"
  fi
}

do_stop() {
  if pidfile_alive; then
    kill "$(cat "$PIDFILE")" && rm -f "$PIDFILE" && ok "หยุดแล้ว"
    return
  fi
  rm -f "$PIDFILE"
  local pid; pid="$(pid_on_port "$(server_port)")"
  if [ -n "$pid" ]; then
    warn "พบ process ที่ใช้ port อยู่ (PID $pid) แต่ไม่ได้เริ่มจากเมนูนี้"
    read -rp "ต้องการ kill PID $pid ไหม? [y/N] " a
    if [[ "$a" =~ ^[Yy]$ ]]; then
      kill "$pid" 2>/dev/null || sudo kill "$pid"
      ok "ส่งสัญญาณหยุดแล้ว"
    fi
  else
    warn "server ไม่ได้รันอยู่"
  fi
}

do_restart() { do_stop; sleep 1; do_start; }

do_status() {
  echo "${BD}Port ที่กำลังฟัง${N}"
  ss -tlnp 2>/dev/null | grep -E ":($(server_port)|$(web_port))[[:space:]]" || echo "  (ไม่มี)"
  echo
  echo "${BD}Log ล่าสุด${N}"
  [ -f "$LOG" ] && tail -n 10 "$LOG" || echo "  (ยังไม่มี log)"
}

do_log() {
  [ -f "$LOG" ] || { warn "ยังไม่มีไฟล์ log"; return; }
  info "ดู log สด (กด Ctrl+C เพื่อกลับเมนู)"
  tail -n 30 -f "$LOG"
}

# ---------- Firewall ----------
fw_menu() {
  if ! command -v ufw >/dev/null; then err "ไม่พบ ufw"; return; fi
  local sp wp; sp="$(server_port)"; wp="$(web_port)"
  echo "${BD}Firewall (ufw)${N}"
  echo "  1) เปิด $sp,$wp ให้ทุกคน"
  echo "  2) เปิด $sp,$wp เฉพาะวง LAN (192.168.1.0/24)"
  echo "  3) ปิด (ลบ rule) $sp,$wp"
  echo "  4) ดูสถานะ"
  echo "  0) กลับ"
  read -rp "เลือก: " c
  case "$c" in
    1) sudo ufw allow "$sp"/tcp && sudo ufw allow "$wp"/tcp && ok "เปิดแล้ว" ;;
    2) sudo ufw allow from 192.168.1.0/24 to any port "$sp,$wp" proto tcp && ok "เปิดเฉพาะ LAN แล้ว" ;;
    3) sudo ufw delete allow "$sp"/tcp; sudo ufw delete allow "$wp"/tcp; ok "ลบ rule แล้ว" ;;
    4) sudo ufw status numbered ;;
    *) return ;;
  esac
}

# ---------- systemd ----------
svc_menu() {
  local unit="/etc/systemd/system/${SERVICE_NAME}.service"
  echo "${BD}ให้รันอัตโนมัติตอนเปิดเครื่อง (systemd)${N}"
  echo "  1) ติดตั้ง + เปิดใช้งาน"
  echo "  2) ถอนการติดตั้ง"
  echo "  3) ดูสถานะ service"
  echo "  0) กลับ"
  read -rp "เลือก: " c
  case "$c" in
    1)
      if server_running; then warn "หยุด server ที่รันอยู่ก่อน เพื่อไม่ให้ port ชน"; do_stop; fi
      sudo tee "$unit" >/dev/null <<EOF
[Unit]
Description=KitsHub server
After=network-online.target
Wants=network-online.target

[Service]
User=$(whoami)
WorkingDirectory=$DIR
ExecStart=$(command -v java) $JAVA_OPTS -cp ./bin:./libs Main server
Restart=on-failure

[Install]
WantedBy=multi-user.target
EOF
      sudo systemctl daemon-reload
      sudo systemctl enable --now "$SERVICE_NAME" && ok "ติดตั้งและเริ่ม service แล้ว"
      ;;
    2)
      sudo systemctl disable --now "$SERVICE_NAME" 2>/dev/null
      sudo rm -f "$unit"; sudo systemctl daemon-reload
      ok "ถอนการติดตั้งแล้ว"
      ;;
    3) systemctl status "$SERVICE_NAME" --no-pager ;;
    *) return ;;
  esac
}

# ---------- Client ----------
kc() { java $JAVA_OPTS -cp "$CP" Main client "$@"; }

client_menu() {
  while true; do
    header
    echo "${BD}Client tools${N} ${DM}(ต่อไปที่ $(cfg_get targetHost):$(cfg_get targetPort))${N}"
    echo "  1) ping"
    echo "  2) สมัครบัญชี (reg)"
    echo "  3) login"
    echo "  4) สร้าง repository"
    echo "  5) รายการ repository"
    echo "  6) ลบ repository"
    echo "  0) กลับ"
    read -rp "เลือก: " c
    case "$c" in
      1) kc ping; pause ;;
      2) kc reg; pause ;;
      3) kc login; pause ;;
      4) read -rp "ชื่อ repo: " n; [ -n "$n" ] && kc repo create "$n"; pause ;;
      5) kc repo list; pause ;;
      6) read -rp "ชื่อ repo ที่จะลบ: " n
         if [ -n "$n" ]; then
           read -rp "ยืนยันลบ '$n'? พิมพ์ชื่อซ้ำเพื่อยืนยัน: " m
           [ "$m" = "$n" ] && kc repo delete "$n" || warn "ยกเลิก"
         fi
         pause ;;
      0) return ;;
    esac
  done
}

# ---------- Config / Backup ----------
show_config() {
  [ -f "$CFG" ] || { err "ไม่พบ $CFG"; return; }
  # ซ่อนรหัสผ่านตอนแสดง
  sed -E 's/("webKeyStorePassword"[[:space:]]*:[[:space:]]*")[^"]+/\1********/' "$CFG"
}

edit_config() {
  local ed="${EDITOR:-nano}"
  command -v "$ed" >/dev/null || ed="vi"
  "$ed" "$CFG"
  if server_running; then warn "ต้อง restart server เพื่อให้ config ใหม่มีผล"; fi
}

do_backup() {
  local f="$DIR/kitshub-backup-$(date +%Y%m%d-%H%M%S).zip"
  info "สำรองข้อมูลไปที่ $f"
  if java $JAVA_OPTS -cp "$CP" Main backup "$f"; then
    chmod 600 "$f" 2>/dev/null
    ok "สำเร็จ (มีฐานข้อมูลผู้ใช้และ key ห้ามแชร์/ห้าม push)"
  else
    err "ล้มเหลว"
  fi
}

# ---------- เมนูหลัก ----------
main_menu() {
  while true; do
    header
    echo "${BD}Server${N}"
    echo "  ${C}1${N}) Start        ${C}2${N}) Stop        ${C}3${N}) Restart"
    echo "  ${C}4${N}) Status & ports                 ${C}5${N}) ดู Log สด"
    echo
    echo "${BD}จัดการ${N}"
    echo "  ${C}6${N}) Build         ${C}7${N}) Client tools  ${C}8${N}) Backup"
    echo "  ${C}9${N}) Firewall      ${C}10${N}) Auto-start (systemd)"
    echo "  ${C}11${N}) ดู Config     ${C}12${N}) แก้ Config"
    echo
    echo "  ${C}0${N}) ออก"
    echo
    read -rp "เลือกเมนู: " c
    echo
    case "$c" in
      1) do_start; pause ;;
      2) do_stop; pause ;;
      3) do_restart; pause ;;
      4) do_status; pause ;;
      5) do_log ;;
      6) do_build; pause ;;
      7) client_menu ;;
      8) do_backup; pause ;;
      9) fw_menu; pause ;;
      10) svc_menu; pause ;;
      11) show_config; pause ;;
      12) edit_config; pause ;;
      0|q|Q) echo "bye"; exit 0 ;;
      *) warn "ไม่มีเมนูนี้"; sleep 1 ;;
    esac
  done
}

main_menu