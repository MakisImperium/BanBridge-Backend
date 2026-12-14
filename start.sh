#!/usr/bin/env bash
# Helmvard: Installation und Betrieb als Docker-Dienst / installation and operation as a Docker service.
#
#   ./start.sh                 Menü / menu
#   ./start.sh install         geführte Einrichtung / guided setup (domain/HTTPS, port, time zone …)
#   ./start.sh help            alle Befehle / all commands
#   ./start.sh --lang en …     Sprache wählen / choose language (de, en); also HV_LANG=en
#
# Alle Einstellungen und Geheimnisse liegen in .env (Rechte 600, nie einchecken).
set -Eeuo pipefail
# Git Bash unter Windows würde Container-Pfade wie /app/… umschreiben; unter Linux wirkungslos
export MSYS_NO_PATHCONV=1

cd "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
readonly ENV_FILE=".env"
readonly APP_JAR="/app/helmvard.jar"
readonly APP_CFG="/app/data/helmvard.yml"

# ------------------------------------------------------------------ Sprache / language

ARGS=()
LANG_ARG=""
while (($#)); do
  case "$1" in
    --lang) LANG_ARG="${2:-}"; shift 2 || shift ;;
    --lang=*) LANG_ARG="${1#*=}"; shift ;;
    *) ARGS+=("$1"); shift ;;
  esac
done
set -- "${ARGS[@]+"${ARGS[@]}"}"

# Reihenfolge: --lang, HV_LANG, gespeicherte Wahl in .env, Systemsprache, sonst Englisch
detect_lang() {
  local v="${LANG_ARG:-${HV_LANG:-}}"
  if [[ -z "$v" && -f "$ENV_FILE" ]]; then v="$(grep -E '^SCRIPT_LANG=' "$ENV_FILE" | tail -n1 | cut -d= -f2- || true)"; fi
  if [[ -z "$v" ]]; then v="${LC_ALL:-${LC_MESSAGES:-${LANG:-}}}"; fi
  case "$v" in de* | DE*) printf 'de' ;; *) printf 'en' ;; esac
}
UI="$(detect_lang)"

t() { [[ "$UI" == "de" ]] && printf '%s' "$1" || printf '%s' "$2"; } # t "Deutsch" "English"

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
  # Breite nach sichtbaren Zeichen, damit der Rahmen in beiden Sprachen schließt
  local tagline len line
  if [[ "$UI" == "de" ]]; then tagline="Leitstelle für euer Netzwerk"; len=28; else tagline="Control room for your network"; len=29; fi
  line="$(printf '─%.0s' $(seq 1 $((len + 15))))"
  printf '\n%s  ┌%s┐%s\n' "$A" "$line" "$X"
  printf '%s  │%s  %sHelmvard%s · %s  %s│%s\n' "$A" "$X" "$B" "$X" "$tagline" "$A" "$X"
  printf '%s  └%s┘%s\n' "$A" "$line" "$X"
}

trap 'printf "\n  %s✗ %s %s%s\n" "$R" "$(t "Abgebrochen in Zeile" "Aborted at line")" "$LINENO" "$X" >&2' ERR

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
  { read -r -p "  $1 ${D}[$(t "j/N" "y/N")]${X} " answer </dev/tty; } 2>/dev/null || true
  [[ "$answer" =~ ^([jJyY]|ja|Ja|yes|Yes)$ ]]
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
  command -v docker >/dev/null 2>&1 || fail "$(t "Docker fehlt. Installation:" "Docker is missing. Install it:") https://docs.docker.com/engine/install/"
  docker compose version >/dev/null 2>&1 || fail "$(t "Docker Compose v2 fehlt (Befehl 'docker compose')." "Docker Compose v2 is missing (command 'docker compose').")"
  docker info >/dev/null 2>&1 || fail "$(t "Docker läuft nicht oder dir fehlen Rechte (Benutzer in Gruppe 'docker' oder sudo)." "Docker is not running or you lack permission (add the user to group 'docker' or use sudo).")"
}

require_install() { [[ -f "$ENV_FILE" ]] || fail "$(t "Noch nicht eingerichtet. Starte mit: ./start.sh install" "Not set up yet. Start with: ./start.sh install")"; }

compose() {
  local profile=()
  [[ -n "$(env_get DOMAIN)" ]] && profile=(--profile https)
  docker compose --env-file "$ENV_FILE" "${profile[@]}" "$@"
}

app_id() { compose ps -q app 2>/dev/null || true; }

wait_healthy() {
  local id status i spin='|/-\'
  printf '  %s ' "$(t "Warte auf Helmvard" "Waiting for Helmvard")"
  for ((i = 0; i < 240; i++)); do
    id="$(app_id)"
    status="$( [[ -n "$id" ]] && docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$id" 2>/dev/null || echo starting)"
    if [[ "$status" == "healthy" ]]; then printf '\r'; ok "$(t "Helmvard läuft" "Helmvard is running")                    "; return 0; fi
    if [[ "$status" == "exited" || "$status" == "dead" ]]; then printf '\n'; compose logs --tail 40 app; fail "$(t "Der Dienst ist beim Start abgebrochen (siehe oben)." "The service stopped during startup (see above).")"; fi
    printf '\b%s' "${spin:i%4:1}"
    sleep 1
  done
  printf '\n'
  fail "$(t "Helmvard wurde nicht rechtzeitig bereit. Logs: ./start.sh logs" "Helmvard did not become ready in time. Logs: ./start.sh logs")"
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

choose_lang() { # bei der Einrichtung fragen, außer die Sprache wurde ausdrücklich gewählt
  [[ -n "$LANG_ARG" || -n "${HV_LANG:-}" ]] && return 0
  printf '\n  %s1%s Deutsch\n  %s2%s English\n' "$A" "$X" "$A" "$X"
  case "$(ask "Sprache / Language" "$([[ "$UI" == "de" ]] && echo 1 || echo 2)")" in
    1 | de | DE) UI="de" ;;
    2 | en | EN) UI="en" ;;
  esac
}

cmd_install() {
  banner
  choose_lang
  check_docker
  if [[ -f "$ENV_FILE" ]]; then
    warn "$(t "Es gibt schon eine Installation. Daten und Geheimnisse bleiben erhalten, nur die Einstellungen werden neu gesetzt." "An installation already exists. Data and secrets are kept; only the settings are set again.")"
    confirm "$(t "Einstellungen neu festlegen?" "Change the settings?")" || exit 0
  fi

  step 1 4 "$(t "Netzwerk" "Network")"
  local name tz
  name="$(ask "$(t "Name eures Netzwerks" "Name of your network")" "$(env_or NETWORK_NAME "$(t "Mein Netzwerk" "My Network")")")"
  tz="$(ask "$(t "Zeitzone für Statistiken" "Time zone for statistics")" "$(env_or TIME_ZONE "Europe/Berlin")")"
  if [[ -d /usr/share/zoneinfo && ! -e "/usr/share/zoneinfo/$tz" ]]; then fail "$(t "Unbekannte Zeitzone:" "Unknown time zone:") $tz ($(t "z. B." "e.g.") Europe/Berlin)"; fi

  step 2 4 "$(t "Erreichbarkeit" "Access")"
  info "$(t "Mit Domain holt Helmvard automatisch ein HTTPS-Zertifikat (Ports 80 und 443 müssen frei sein)." "With a domain, Helmvard obtains an HTTPS certificate automatically (ports 80 and 443 must be free).")"
  info "$(t "Der verschlüsselte Teamchat braucht HTTPS, außer beim Aufruf über localhost." "The encrypted team chat requires HTTPS, except when opened via localhost.")"
  local domain bind port
  domain="$(ask "$(t "Domain, z. B. panel.example.com (leer = ohne Domain)" "Domain, e.g. panel.example.com (empty = no domain)")" "$(env_get DOMAIN)")"
  if [[ -n "$domain" ]]; then
    [[ "$domain" =~ ^[A-Za-z0-9.-]+\.[A-Za-z]{2,}$ ]] || fail "$(t "Das sieht nicht nach einer Domain aus:" "This does not look like a domain:") $domain"
    info "$(t "Der DNS-Eintrag von $domain muss auf diesen Server zeigen." "The DNS record of $domain must point to this server.")"
    bind="127.0.0.1"
    port="$(env_or HTTP_PORT 8080)"
  else
    printf '  %s1%s %s\n' "$A" "$X" "$(t "Nur auf diesem Server (127.0.0.1, z. B. per SSH-Tunnel)" "Only on this server (127.0.0.1, e.g. through an SSH tunnel)")"
    printf '  %s2%s %s\n' "$A" "$X" "$(t "Im ganzen Netzwerk erreichbar (0.0.0.0, ohne HTTPS)" "Reachable from the whole network (0.0.0.0, without HTTPS)")"
    case "$(ask "$(t "Auswahl" "Choice")" "1")" in 2) bind="0.0.0.0" ;; *) bind="127.0.0.1" ;; esac
    port="$(ask "Port" "$(env_or HTTP_PORT 8080)")"
    [[ "$port" =~ ^[0-9]{2,5}$ ]] || fail "$(t "Ungültiger Port:" "Invalid port:") $port"
  fi

  step 3 4 "$(t "Optional" "Optional")"
  local hook
  hook="$(ask "$(t "Discord-Webhook für Bans und Warnungen (leer = aus)" "Discord webhook for bans and alerts (empty = off)")" "$(env_get DISCORD_WEBHOOK)")"
  if [[ -n "$hook" && ! "$hook" =~ ^https://(discord|discordapp)\.com/api/webhooks/ ]]; then fail "$(t "Das ist keine Discord-Webhook-URL." "This is not a Discord webhook URL.")"; fi

  step 4 4 "$(t "Einrichten und starten" "Set up and start")"
  umask 077
  env_set SCRIPT_LANG "$UI"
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
  ok "$(t "Einstellungen und Geheimnisse in .env (nur für dich lesbar)" "Settings and secrets saved in .env (readable only by you)")"

  info "$(t "Baue das Image, das dauert beim ersten Mal ein paar Minuten …" "Building the image; the first time takes a few minutes …")"
  compose build --pull app >/dev/null
  ok "$(t "Image gebaut" "Image built")"
  compose up -d --remove-orphans >/dev/null 2>&1 || compose up -d --remove-orphans
  wait_healthy
  summary
}

summary() {
  local url state
  url="$(base_url)"
  state="$(setup_state)"
  printf '\n%s  %s%s\n\n' "$B" "$(t "Helmvard ist bereit" "Helmvard is ready")" "$X"
  printf '  %-11s %s%s/admin/login%s\n' "$(t "Adresse" "Address")" "$A" "$url" "$X"
  if [[ "$state" == "200" ]]; then
    printf '  %-11s %s%s/setup?token=%s%s\n' "$(t "Einrichtung" "Setup")" "$A" "$url" "$(env_get SETUP_TOKEN)" "$X"
    printf '\n  %s%s%s\n' "$D" "$(t "Diesen Link nur selbst öffnen. Er gilt, bis die Einrichtung abgeschlossen ist." "Open this link yourself only. It stays valid until the setup is completed.")" "$X"
  fi
  if [[ -z "$(env_get DOMAIN)" && "$(env_get BIND_ADDRESS)" == "127.0.0.1" ]]; then
    printf '\n  %s%s%s ssh -L %s:127.0.0.1:%s <server>  %s\n' "$D" "$(t "Von deinem Rechner aus:" "From your computer:")" "$X" "$(env_get HTTP_PORT)" "$(env_get HTTP_PORT)" "$(t "und dann die Adresse oben öffnen" "then open the address above")"
  fi
  printf '\n  %sBackup:%s ./start.sh backup    %sStatus:%s ./start.sh status    %s%s:%s ./start.sh help\n\n' "$D" "$X" "$D" "$X" "$D" "$(t "Hilfe" "Help")" "$X"
}

cmd_setup_link() {
  require_install
  case "$(setup_state)" in
    200) printf '\n  %s%s/setup?token=%s%s\n\n' "$A" "$(base_url)" "$(env_get SETUP_TOKEN)" "$X" ;;
    302) ok "$(t "Helmvard ist bereits eingerichtet. Anmeldung:" "Helmvard is already set up. Sign in:") $(base_url)/admin/login" ;;
    *) fail "$(t "Helmvard antwortet nicht. Läuft der Dienst? ./start.sh status" "Helmvard does not respond. Is the service running? ./start.sh status")" ;;
  esac
}

cmd_start()   { require_install; check_docker; compose up -d >/dev/null; wait_healthy; summary; }
cmd_stop()    { require_install; check_docker; compose stop; ok "$(t "Gestoppt. Daten bleiben erhalten." "Stopped. Data is kept.")"; }
cmd_restart() { require_install; check_docker; compose restart app >/dev/null; wait_healthy; }
cmd_logs()    { require_install; compose logs -f --tail "${1:-200}" app; }

cmd_status() {
  require_install
  check_docker
  printf '\n'
  compose ps --format 'table {{.Service}}\t{{.Status}}'
  printf '\n  %-9s %s/admin/login\n' "$(t "Adresse" "Address")" "$(base_url)"
  printf '  %-9s %s · %s %s\n\n' "$(t "Netzwerk" "Network")" "$(env_get NETWORK_NAME)" "$(t "Zeitzone" "time zone")" "$(env_get TIME_ZONE)"
}

cmd_update() {
  require_install
  check_docker
  if [[ -d .git ]]; then
    info "$(t "Hole die neueste Version …" "Fetching the latest version …")"
    git pull --ff-only || fail "$(t "git pull ging nicht ohne Konflikte. Bitte lokal prüfen." "git pull could not complete without conflicts. Please check locally.")"
  fi
  cmd_backup
  info "$(t "Baue neu …" "Rebuilding …")"
  compose build --pull app >/dev/null
  compose up -d >/dev/null
  wait_healthy
  ok "$(t "Aktualisiert. Datenbank-Änderungen hat Helmvard beim Start selbst eingespielt." "Updated. Helmvard applied any database changes on startup.")"
}

cmd_backup() {
  require_install
  check_docker
  mkdir -p backups && chmod 700 backups
  local file="backups/helmvard-$(date +%Y%m%d-%H%M%S).sql.gz"
  compose exec -T db sh -c 'exec mysqldump -uroot -p"$MYSQL_ROOT_PASSWORD" --single-transaction --routines --triggers --no-tablespaces helmvard 2>/dev/null' | gzip >"$file"
  chmod 600 "$file"
  [[ -s "$file" ]] || fail "$(t "Backup ist leer, bitte ./start.sh logs prüfen." "The backup is empty, please check ./start.sh logs.")"
  ok "Backup: $file ($(du -h "$file" | cut -f1))"
  info "$(t "Bewahre zusätzlich .env sicher auf: ohne DATA_KEY lassen sich 2FA-Einträge nicht entschlüsseln." "Also keep .env in a safe place: without DATA_KEY, 2FA secrets cannot be decrypted.")"
}

cmd_restore() {
  require_install
  check_docker
  local file="${1:-}"
  [[ -f "$file" ]] || fail "$(t "Datei fehlt. Aufruf:" "File missing. Usage:") ./start.sh restore backups/helmvard-….sql.gz"
  warn "$(t "Das ersetzt alle aktuellen Daten durch das Backup" "This replaces all current data with the backup") $file."
  confirm "$(t "Wirklich wiederherstellen?" "Really restore?")" || exit 0
  cmd_backup
  compose stop app >/dev/null
  gunzip -c "$file" | compose exec -T db sh -c 'exec mysql -uroot -p"$MYSQL_ROOT_PASSWORD" helmvard'
  compose start app >/dev/null
  wait_healthy
  ok "$(t "Wiederhergestellt." "Restored.")"
}

cmd_reset_root() {
  require_install
  check_docker
  local pw pw2
  pw="$(ask_secret "$(t "Neues root-Passwort (mindestens 12 Zeichen)" "New root password (at least 12 characters)")")"
  pw2="$(ask_secret "$(t "Wiederholen" "Repeat")")"
  [[ "$pw" == "$pw2" ]] || fail "$(t "Die Passwörter stimmen nicht überein." "The passwords do not match.")"
  # Passwort nur über die Umgebung weitergeben, nicht als Argument (Prozessliste)
  HV_NEW_PASSWORD="$pw" compose exec -T -e HV_NEW_PASSWORD app java -jar "$APP_JAR" admin resetroot "$APP_CFG"
}

cmd_reset_2fa() {
  require_install
  check_docker
  local user="${1:-}"
  [[ -n "$user" ]] || user="$(ask "$(t "Benutzername" "Username")" "")"
  [[ -n "$user" ]] || fail "$(t "Benutzername fehlt." "Username missing.")"
  compose exec -T app java -jar "$APP_JAR" admin reset2fa "$user" "$APP_CFG"
}

cmd_config() {
  require_install
  printf '\n%s  %s%s\n\n' "$B" "$(t "Aktuelle Einstellungen" "Current settings")" "$X"
  local k
  for k in SCRIPT_LANG NETWORK_NAME TIME_ZONE DOMAIN BIND_ADDRESS HTTP_PORT DISCORD_WEBHOOK; do
    printf '  %-16s %s\n' "$k" "$(env_get "$k" | sed 's#\(webhooks/[0-9]*/\).*#\1…#')"
  done
  printf '\n  %s%s%s\n\n' "$D" "$(t "Geheimnisse (Passwörter, DATA_KEY) werden nicht angezeigt." "Secrets (passwords, DATA_KEY) are not shown.")" "$X"
  confirm "$(t "Einstellungen ändern?" "Change the settings?")" || return 0
  cmd_install
}

cmd_uninstall() {
  require_install
  check_docker
  if [[ "${1:-}" == "--purge" ]]; then
    warn "$(t "Löscht Helmvard samt Datenbank, Profilbildern und Chatverläufen unwiderruflich." "Deletes Helmvard including the database, profile pictures and chat history permanently.")"
    confirm "$(t "Alles löschen?" "Delete everything?")" && confirm "$(t "Wirklich? Es gibt kein Zurück." "Really? There is no way back.")" || exit 0
    compose down -v --remove-orphans
    rm -f "$ENV_FILE"
    ok "$(t "Entfernt. Backups in ./backups bleiben liegen." "Removed. Backups in ./backups are kept.")"
  else
    compose down --remove-orphans
    ok "$(t "Dienste entfernt, Daten bleiben erhalten. Mit ./start.sh start wieder starten." "Services removed, data is kept. Start again with ./start.sh start.")"
  fi
}

cmd_help() {
  banner
  if [[ "$UI" == "de" ]]; then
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

  ${B}Sprache${X}
    --lang de|en       Sprache wählen, z. B. ./start.sh --lang en help (oder HV_LANG=en)

EOF
  else
    cat <<EOF

  ${B}Setup${X}
    install            Guided setup and start (can be run again, data is kept)
    setup-link         Show the link to the setup assistant
    config             Show and change the settings

  ${B}Operation${X}
    start | stop | restart | status
    logs [lines]       Live log of the panel
    update             Fetch the latest version, back up, rebuild, start

  ${B}Data${X}
    backup             Back up the database to ./backups
    restore <file>     Restore a backup (takes a backup first)

  ${B}Emergency${X}
    reset-root         New password for the main account root
    reset-2fa <user>   Reset an account's 2FA (lost phone)
    uninstall [--purge]  Remove the services; with --purge also all data

  ${B}Language${X}
    --lang de|en       Choose the language, e.g. ./start.sh --lang de help (or HV_LANG=de)

EOF
  fi
}

menu() {
  banner
  local items
  if [[ "$UI" == "de" ]]; then
    items=("Einrichten / Einstellungen ändern:install" "Status:status" "Einrichtungslink anzeigen:setup-link" "Starten:start"
      "Stoppen:stop" "Neu starten:restart" "Logs ansehen:logs" "Aktualisieren:update" "Backup erstellen:backup"
      "root-Passwort zurücksetzen:reset-root" "2FA zurücksetzen:reset-2fa" "Hilfe:help")
  else
    items=("Set up / change settings:install" "Status:status" "Show setup link:setup-link" "Start:start"
      "Stop:stop" "Restart:restart" "View logs:logs" "Update:update" "Create backup:backup"
      "Reset root password:reset-root" "Reset 2FA:reset-2fa" "Help:help")
  fi
  printf '\n'
  local i
  for i in "${!items[@]}"; do printf '  %s%2d%s  %s\n' "$A" "$((i + 1))" "$X" "${items[i]%%:*}"; done
  printf '\n'
  local pick
  pick="$(ask "$(t "Auswahl" "Choice")" "")"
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
    *) cmd_help; fail "$(t "Unbekannter Befehl:" "Unknown command:") $cmd" ;;
  esac
}

run "$@"
