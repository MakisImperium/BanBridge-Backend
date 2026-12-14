#!/usr/bin/env bash
# Helmvard: Installation und Betrieb als Docker-Dienst.
#
#   ./start.sh                 Menü
#   ./start.sh install         geführte Einrichtung (Domain/HTTPS, Port, Zeitzone …) und Start
#   ./start.sh help            alle Befehle
#
# Alle Einstellungen und Geheimnisse liegen in .env (Rechte 600, nie einchecken).
set -Eeuo pipefail
# Git Bash unter Windows würde Container-Pfade wie /app/… umschreiben; unter Linux wirkungslos
export MSYS_NO_PATHCONV=1

cd "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
readonly ENV_FILE=".env"
readonly APP_JAR="/app/helmvard.jar"
readonly APP_CFG="/app/data/helmvard.yml"

# ------------------------------------------------------------------ Ausgabe

if [[ -t 1 && -z "${NO_COLOR:-}" ]]; then
  B=$'\e[1m' D=$'\e[2m' G=$'\e[32m' A=$'\e[38;5;179m' R=$'\e[31m' X=$'\e[0m'
else
  B="" D="" G="" A="" R="" X=""
fi

ok()   { printf '  %s✓%s %s\n' "$G" "$X" "$*"; }
info() { printf '  %s•%s %s\n' "$D" "$X" "$*"; }
warn() { printf '  %s!%s %s\n' "$A" "$X" "$*"; }
fail() { printf '\n  %s✗ %s%s\n\n' "$R" "$*" "$X" >&2; exit 1; }
step() { printf '\n%s[%s/%s]%s %s%s%s\n' "$A" "$1" "$2" "$X" "$B" "$3" "$X"; }

banner() {
  printf '\n%s  ┌──────────────────────────────────────────┐%s\n' "$A" "$X"
  printf '%s  │%s  %sHelmvard%s · Leitstelle für euer Netzwerk  %s│%s\n' "$A" "$X" "$B" "$X" "$A" "$X"
  printf '%s  └──────────────────────────────────────────┘%s\n' "$A" "$X"
}

trap 'printf "\n  %s✗ Abgebrochen in Zeile %s%s\n" "$R" "$LINENO" "$X" >&2' ERR

# ------------------------------------------------------------------ Eingaben

ask() { # ask "Frage" "Standard"
  local answer
  { read -r -p "  $1${2:+ ${D}[$2]${X}}: " answer </dev/tty; } 2>/dev/null || true
  printf '%s' "${answer:-$2}"
}

ask_secret() {
  local answer
  { read -r -s -p "  $1: " answer </dev/tty; } 2>/dev/null || true
  { echo >/dev/tty; } 2>/dev/null || true
  printf '%s' "$answer"
}

confirm() { # confirm "Frage" -> 0 bei ja
  local answer
  { read -r -p "  $1 ${D}[j/N]${X} " answer </dev/tty; } 2>/dev/null || true
  [[ "$answer" =~ ^([jJyY]|ja|Ja|yes)$ ]]
}

# ------------------------------------------------------------------ .env

env_get() { [[ -f "$ENV_FILE" ]] && grep -E "^$1=" "$ENV_FILE" | tail -n1 | cut -d= -f2- || true; }

env_set() { # Wert ohne Shell-Escaping setzen (awk liest ihn aus der Umgebung)
  local key="$1"
  touch "$ENV_FILE" && chmod 600 "$ENV_FILE"
  KEY="$key" VAL="$2" awk 'BEGIN{k=ENVIRON["KEY"]; v=ENVIRON["VAL"]; done=0}
    $0 ~ "^"k"=" {print k"="v; done=1; next} {print}
    END{if(!done) print k"="v}' "$ENV_FILE" >"$ENV_FILE.tmp"
  mv "$ENV_FILE.tmp" "$ENV_FILE"
  chmod 600 "$ENV_FILE"
}

env_or() { local v; v="$(env_get "$1")"; printf '%s' "${v:-$2}"; } # Wert aus .env oder Standard

rand_b64() { head -c "$1" /dev/urandom | base64 | tr -d '\n'; }
rand_alnum() { LC_ALL=C tr -dc 'A-Za-z0-9' </dev/urandom | head -c "$1" || true; }

# vorhandenes Geheimnis behalten, sonst neu erzeugen (neue Werte würden Datenbank bzw. 2FA unbrauchbar machen)
keep_or_new() { local v; v="$(env_get "$1")"; [[ -n "$v" ]] && printf '%s' "$v" || printf '%s' "$2"; }

# ------------------------------------------------------------------ Docker

check_docker() {
  command -v docker >/dev/null 2>&1 || fail "Docker fehlt. Installation: https://docs.docker.com/engine/install/"
  docker compose version >/dev/null 2>&1 || fail "Docker Compose v2 fehlt (Befehl 'docker compose')."
  docker info >/dev/null 2>&1 || fail "Docker läuft nicht oder dir fehlen Rechte (Benutzer in Gruppe 'docker' oder sudo)."
}

require_install() { [[ -f "$ENV_FILE" ]] || fail "Noch nicht eingerichtet. Starte mit: ./start.sh install"; }

compose() {
  local profile=()
  [[ -n "$(env_get DOMAIN)" ]] && profile=(--profile https)
  docker compose --env-file "$ENV_FILE" "${profile[@]}" "$@"
}

app_id() { compose ps -q app 2>/dev/null || true; }

wait_healthy() {
  local id status i spin='|/-\'
  printf '  Warte auf Helmvard '
  for ((i = 0; i < 240; i++)); do
    id="$(app_id)"
    status="$( [[ -n "$id" ]] && docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$id" 2>/dev/null || echo starting)"
    if [[ "$status" == "healthy" ]]; then printf '\r'; ok "Helmvard läuft                    "; return 0; fi
    if [[ "$status" == "exited" || "$status" == "dead" ]]; then printf '\n'; compose logs --tail 40 app; fail "Der Dienst ist beim Start abgebrochen (siehe oben)."; fi
    printf '\b%s' "${spin:i%4:1}"
    sleep 1
  done
  printf '\n'
  fail "Helmvard wurde nicht rechtzeitig bereit. Logs: ./start.sh logs"
}

host_ip() { hostname -I 2>/dev/null | awk '{print $1}' || true; }

base_url() {
  local domain bind port
  domain="$(env_get DOMAIN)" bind="$(env_get BIND_ADDRESS)" port="$(env_get HTTP_PORT)"
  if [[ -n "$domain" ]]; then printf 'https://%s' "$domain"; return; fi
  if [[ "$bind" == "0.0.0.0" ]]; then printf 'http://%s:%s' "$(host_ip || echo SERVER-IP)" "${port:-8080}"; return; fi
  printf 'http://127.0.0.1:%s' "${port:-8080}"
}

# Fragt im Container, ob der Assistent noch offen ist (kein curl nötig)
setup_state() {
  local token code
  token="$(env_get SETUP_TOKEN)"
  code="$(compose exec -T app bash -c "exec 3<>/dev/tcp/127.0.0.1/8080 && printf 'GET /setup?token=$token HTTP/1.0\r\nHost: localhost\r\n\r\n' >&3 && head -n1 <&3" 2>/dev/null | awk '{print $2}')" || true
  printf '%s' "${code:-?}"
}

# ------------------------------------------------------------------ Befehle

cmd_install() {
  banner
  check_docker
  if [[ -f "$ENV_FILE" ]]; then
    warn "Es gibt schon eine Installation. Daten und Geheimnisse bleiben erhalten, nur die Einstellungen werden neu gesetzt."
    confirm "Einstellungen neu festlegen?" || exit 0
  fi

  step 1 4 "Netzwerk"
  local name tz
  name="$(ask "Name eures Netzwerks" "$(env_or NETWORK_NAME "Mein Netzwerk")")"
  tz="$(ask "Zeitzone für Statistiken" "$(env_or TIME_ZONE "Europe/Berlin")")"
  if [[ -d /usr/share/zoneinfo && ! -e "/usr/share/zoneinfo/$tz" ]]; then fail "Unbekannte Zeitzone: $tz (z. B. Europe/Berlin)"; fi

  step 2 4 "Erreichbarkeit"
  info "Mit Domain holt Helmvard automatisch ein HTTPS-Zertifikat (Ports 80 und 443 müssen frei sein)."
  info "Der verschlüsselte Teamchat braucht HTTPS, außer beim Aufruf über localhost."
  local domain bind port
  domain="$(ask "Domain, z. B. panel.example.com (leer = ohne Domain)" "$(env_get DOMAIN)")"
  if [[ -n "$domain" ]]; then
    [[ "$domain" =~ ^[A-Za-z0-9.-]+\.[A-Za-z]{2,}$ ]] || fail "Das sieht nicht nach einer Domain aus: $domain"
    info "Der DNS-Eintrag von $domain muss auf diesen Server zeigen."
    bind="127.0.0.1"
    port="$(env_or HTTP_PORT 8080)"
  else
    printf '  %s1%s Nur auf diesem Server (127.0.0.1, z. B. per SSH-Tunnel)\n' "$A" "$X"
    printf '  %s2%s Im ganzen Netzwerk erreichbar (0.0.0.0, ohne HTTPS)\n' "$A" "$X"
    case "$(ask "Auswahl" "1")" in 2) bind="0.0.0.0" ;; *) bind="127.0.0.1" ;; esac
    port="$(ask "Port" "$(env_or HTTP_PORT 8080)")"
    [[ "$port" =~ ^[0-9]{2,5}$ ]] || fail "Ungültiger Port: $port"
  fi

  step 3 4 "Optional"
  local hook
  hook="$(ask "Discord-Webhook für Bans und Warnungen (leer = aus)" "$(env_get DISCORD_WEBHOOK)")"
  if [[ -n "$hook" && ! "$hook" =~ ^https://(discord|discordapp)\.com/api/webhooks/ ]]; then fail "Das ist keine Discord-Webhook-URL."; fi

  step 4 4 "Einrichten und starten"
  umask 077
  env_set NETWORK_NAME "$name"
  env_set TIME_ZONE "$tz"
  env_set DOMAIN "$domain"
  env_set BIND_ADDRESS "$bind"
  env_set HTTP_PORT "$port"
  env_set DISCORD_WEBHOOK "$hook"
  env_set DB_PASSWORD "$(keep_or_new DB_PASSWORD "$(rand_alnum 32)")"
  env_set DB_ROOT_PASSWORD "$(keep_or_new DB_ROOT_PASSWORD "$(rand_alnum 32)")"
  env_set DATA_KEY "$(keep_or_new DATA_KEY "$(rand_b64 32)")"
  env_set SETUP_TOKEN "$(keep_or_new SETUP_TOKEN "$(rand_alnum 32)")"
  ok "Einstellungen und Geheimnisse in .env (nur für dich lesbar)"

  info "Baue das Image, das dauert beim ersten Mal ein paar Minuten …"
  compose build --pull app >/dev/null
  ok "Image gebaut"
  compose up -d --remove-orphans >/dev/null 2>&1 || compose up -d --remove-orphans
  wait_healthy
  summary
}

summary() {
  local url state
  url="$(base_url)"
  state="$(setup_state)"
  printf '\n%s  Helmvard ist bereit%s\n\n' "$B" "$X"
  printf '  Adresse   %s%s/admin/login%s\n' "$A" "$url" "$X"
  if [[ "$state" == "200" ]]; then
    printf '  Einrichtung %s%s/setup?token=%s%s\n' "$A" "$url" "$(env_get SETUP_TOKEN)" "$X"
    printf '\n  %sDiesen Link nur selbst öffnen. Er gilt, bis die Einrichtung abgeschlossen ist.%s\n' "$D" "$X"
  fi
  if [[ -z "$(env_get DOMAIN)" && "$(env_get BIND_ADDRESS)" == "127.0.0.1" ]]; then
    printf '\n  %sVon deinem Rechner aus:%s ssh -L %s:127.0.0.1:%s <server>  und dann die Adresse oben öffnen\n' "$D" "$X" "$(env_get HTTP_PORT)" "$(env_get HTTP_PORT)"
  fi
  printf '\n  %sBackup:%s ./start.sh backup    %sStatus:%s ./start.sh status    %sHilfe:%s ./start.sh help\n\n' "$D" "$X" "$D" "$X" "$D" "$X"
}

cmd_setup_link() {
  require_install
  case "$(setup_state)" in
    200) printf '\n  %s%s/setup?token=%s%s\n\n' "$A" "$(base_url)" "$(env_get SETUP_TOKEN)" "$X" ;;
    302) ok "Helmvard ist bereits eingerichtet. Anmeldung: $(base_url)/admin/login" ;;
    *) fail "Helmvard antwortet nicht. Läuft der Dienst? ./start.sh status" ;;
  esac
}

cmd_start()   { require_install; check_docker; compose up -d >/dev/null; wait_healthy; summary; }
cmd_stop()    { require_install; check_docker; compose stop; ok "Gestoppt. Daten bleiben erhalten."; }
cmd_restart() { require_install; check_docker; compose restart app >/dev/null; wait_healthy; }
cmd_logs()    { require_install; compose logs -f --tail "${1:-200}" app; }

cmd_status() {
  require_install
  check_docker
  printf '\n'
  compose ps --format 'table {{.Service}}\t{{.Status}}'
  printf '\n  Adresse   %s/admin/login\n' "$(base_url)"
  printf '  Netzwerk  %s · Zeitzone %s\n\n' "$(env_get NETWORK_NAME)" "$(env_get TIME_ZONE)"
}

cmd_update() {
  require_install
  check_docker
  if [[ -d .git ]]; then
    info "Hole die neueste Version …"
    git pull --ff-only || fail "git pull ging nicht ohne Konflikte. Bitte lokal prüfen."
  fi
  cmd_backup
  info "Baue neu …"
  compose build --pull app >/dev/null
  compose up -d >/dev/null
  wait_healthy
  ok "Aktualisiert. Datenbank-Änderungen hat Helmvard beim Start selbst eingespielt."
}

cmd_backup() {
  require_install
  check_docker
  mkdir -p backups && chmod 700 backups
  local file="backups/helmvard-$(date +%Y%m%d-%H%M%S).sql.gz"
  compose exec -T db sh -c 'exec mysqldump -uroot -p"$MYSQL_ROOT_PASSWORD" --single-transaction --routines --triggers --no-tablespaces helmvard 2>/dev/null' | gzip >"$file"
  chmod 600 "$file"
  [[ -s "$file" ]] || fail "Backup ist leer, bitte ./start.sh logs prüfen."
  ok "Backup: $file ($(du -h "$file" | cut -f1))"
  info "Bewahre zusätzlich .env sicher auf: ohne DATA_KEY lassen sich 2FA-Einträge nicht entschlüsseln."
}

cmd_restore() {
  require_install
  check_docker
  local file="${1:-}"
  [[ -f "$file" ]] || fail "Datei fehlt. Aufruf: ./start.sh restore backups/helmvard-….sql.gz"
  warn "Das ersetzt alle aktuellen Daten durch das Backup $file."
  confirm "Wirklich wiederherstellen?" || exit 0
  cmd_backup
  compose stop app >/dev/null
  gunzip -c "$file" | compose exec -T db sh -c 'exec mysql -uroot -p"$MYSQL_ROOT_PASSWORD" helmvard'
  compose start app >/dev/null
  wait_healthy
  ok "Wiederhergestellt."
}

cmd_reset_root() {
  require_install
  check_docker
  local pw pw2
  pw="$(ask_secret "Neues root-Passwort (mindestens 12 Zeichen)")"
  pw2="$(ask_secret "Wiederholen")"
  [[ "$pw" == "$pw2" ]] || fail "Die Passwörter stimmen nicht überein."
  # Passwort nur über die Umgebung weitergeben, nicht als Argument (Prozessliste)
  HV_NEW_PASSWORD="$pw" compose exec -T -e HV_NEW_PASSWORD app java -jar "$APP_JAR" admin resetroot "$APP_CFG"
}

cmd_reset_2fa() {
  require_install
  check_docker
  local user="${1:-}"
  [[ -n "$user" ]] || user="$(ask "Benutzername" "")"
  [[ -n "$user" ]] || fail "Benutzername fehlt."
  compose exec -T app java -jar "$APP_JAR" admin reset2fa "$user" "$APP_CFG"
}

cmd_config() {
  require_install
  printf '\n%s  Aktuelle Einstellungen%s\n\n' "$B" "$X"
  local k
  for k in NETWORK_NAME TIME_ZONE DOMAIN BIND_ADDRESS HTTP_PORT DISCORD_WEBHOOK; do
    printf '  %-16s %s\n' "$k" "$(env_get "$k" | sed 's#\(webhooks/[0-9]*/\).*#\1…#')"
  done
  printf '\n  %sGeheimnisse (Passwörter, DATA_KEY) werden nicht angezeigt.%s\n\n' "$D" "$X"
  confirm "Einstellungen ändern?" || return 0
  cmd_install
}

cmd_uninstall() {
  require_install
  check_docker
  if [[ "${1:-}" == "--purge" ]]; then
    warn "Löscht Helmvard samt Datenbank, Profilbildern und Chatverläufen unwiderruflich."
    confirm "Alles löschen?" && confirm "Wirklich? Es gibt kein Zurück." || exit 0
    compose down -v --remove-orphans
    rm -f "$ENV_FILE"
    ok "Entfernt. Backups in ./backups bleiben liegen."
  else
    compose down --remove-orphans
    ok "Dienste entfernt, Daten bleiben erhalten. Mit ./start.sh start wieder starten."
  fi
}

cmd_help() {
  banner
  cat <<EOF

  ${B}Einrichtung${X}
    install            Geführte Einrichtung und Start (erneut aufrufbar, Daten bleiben)
    setup-link         Link zum Einrichtungsassistenten im Browser anzeigen
    config             Einstellungen anzeigen und ändern

  ${B}Betrieb${X}
    start | stop | restart | status
    logs [zeilen]      Live-Log des Panels
    update             Neueste Version holen, Backup, neu bauen, starten

  ${B}Daten${X}
    backup             Datenbank sichern nach ./backups
    restore <datei>    Backup einspielen (vorher automatisches Backup)

  ${B}Notfall${X}
    reset-root         Neues Passwort für das Hauptkonto root
    reset-2fa <user>   2FA eines Kontos zurücksetzen (verlorenes Handy)
    uninstall [--purge]  Dienste entfernen; mit --purge auch alle Daten

EOF
}

menu() {
  banner
  local items=("Einrichten / Einstellungen ändern:install" "Status:status" "Einrichtungslink anzeigen:setup-link" "Starten:start"
    "Stoppen:stop" "Neu starten:restart" "Logs ansehen:logs" "Aktualisieren:update" "Backup erstellen:backup"
    "root-Passwort zurücksetzen:reset-root" "2FA zurücksetzen:reset-2fa" "Hilfe:help")
  printf '\n'
  local i
  for i in "${!items[@]}"; do printf '  %s%2d%s  %s\n' "$A" "$((i + 1))" "$X" "${items[i]%%:*}"; done
  printf '\n'
  local pick
  pick="$(ask "Auswahl" "")"
  [[ "$pick" =~ ^[0-9]+$ && pick -ge 1 && pick -le ${#items[@]} ]] || exit 0
  run "${items[pick - 1]##*:}"
}

run() {
  local cmd="${1:-}"
  shift || true
  case "$cmd" in
    install) cmd_install ;;
    setup-link) cmd_setup_link ;;
    start) cmd_start ;;
    stop) cmd_stop ;;
    restart) cmd_restart ;;
    status) cmd_status ;;
    logs) cmd_logs "$@" ;;
    update) cmd_update ;;
    backup) cmd_backup ;;
    restore) cmd_restore "$@" ;;
    reset-root) cmd_reset_root ;;
    reset-2fa) cmd_reset_2fa "$@" ;;
    config) cmd_config ;;
    uninstall) cmd_uninstall "$@" ;;
    help | -h | --help) cmd_help ;;
    "") if [[ -t 0 ]]; then menu; else cmd_help; fi ;;
    *) cmd_help; fail "Unbekannter Befehl: $cmd" ;;
  esac
}

run "$@"
