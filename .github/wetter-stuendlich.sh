#!/usr/bin/env bash
# wetter-stuendlich.sh ORDNER -- vorbereitetes Wetter fuer die Wetterseite (NEU 2026-12-30)
#
# Laeuft im Repo der Website (Arbeitsablauf daten-stuendlich.yml). Holt offene Daten des Deutschen Wetterdienstes
# (https://opendata.dwd.de) und legt daraus wetter-stand.txt, wetter-radar.txt und je Stadt eine Datei nach ORDNER (schule/
# der Website). Das Umrechnen macht Wetterauszug.java neben diesem Skript, eine einzelne Datei nur mit dem JDK.
# Was sich nicht holen laesst, kommt von der laufenden Website (SEITE), wenn es dort juenger als ein Tag ist, mit seiner
# alten Zeit. Das Skript endet immer mit 0: eine Seite mit alten Daten ist besser als keine.
set -u
ORDNER=${1:?Aufruf: wetter-stuendlich.sh ORDNER}
HIER=$(cd "$(dirname "$0")" && pwd)
SEITE=${SEITE:-}
QUELLE=${QUELLE:-https://opendata.dwd.de/weather}
ORTE=${ORTE:-$HIER/wetter-orte.txt}
PROGRAMM=${PROGRAMM:-$HIER/Wetterauszug.java}
KENNZEILE="wetterauszug 1"
JETZT=$(date +%s)
ARBEIT=$(mktemp -d)
mkdir -p "$ARBEIT/roh" "$ARBEIT/neu" "$ARBEIT/klassen"
declare -A ZEIT=()   # leer, nicht ungesetzt: sonst bricht set -u beim Zaehlen ab

pfad() { if command -v cygpath > /dev/null; then cygpath -m "$1"; else echo "$1"; fi; }

lies() {   # Standdatei -> Zeilen "name zeit"
    [ "$(head -n 1 "$1" 2>/dev/null | tr -d '\r')" = "$KENNZEILE" ] || return 0
    tr -d '\r' < "$1" | grep -E '^[a-z0-9-]+=[0-9]{10}$' | tr '=' ' '
}

hole() { curl --silent --show-error --fail --retry 2 --connect-timeout 15 --max-time 120 "$@"; }   # Fehler auch bei 404

# 1. Regenradar: der juengste Verbund ganz, von den sechs davor nur der Anfang mit dem gemessenen Bild
if hole --output "$ARBEIT/roh/radar.tar" "$QUELLE/radar/composite/rv/composite_rv_LATEST.tar"; then
    N=$(head -c 100 "$ARBEIT/roh/radar.tar" | tr -d '\0')
    if [[ $N =~ ^composite_rv_([0-9]{4})([0-9]{2})([0-9]{2})_([0-9]{2})([0-9]{2})_ ]]; then
        M=("${BASH_REMATCH[@]}")
        for k in 10 20 30 40 50 60; do
            T=$(date -u -d "${M[1]}-${M[2]}-${M[3]} ${M[4]}:${M[5]} UTC - $k minutes" +%Y%m%d_%H%M)
            hole --range 0-2097151 --output "$ARBEIT/roh/radar-$k.tar" "$QUELLE/radar/composite/rv/composite_rv_$T.tar" || echo "Radar vor $k Minuten fehlt"
        done
    fi
fi

# 2. Je Stadt Vorhersage und Messung, hoechstens vier Abrufe zugleich
tr -d '\r' < "$ORTE" | grep -v '^#' | awk -F';' -v q="$QUELLE" -v r="$(pfad "$ARBEIT/roh")" 'NF == 7 {
    if (!v[$4]++) printf "url = \"%s/local_forecasts/mos/MOSMIX_L/single_stations/%s/kml/MOSMIX_L_LATEST_%s.kmz\"\noutput = \"%s/%s.kmz\"\n", q, $4, $4, r, $4
    if (!m[$5]++) printf "url = \"%s/weather_reports/poi/%s-BEOB.csv\"\noutput = \"%s/%s.csv\"\n", q, $5, r, $5 }' > "$ARBEIT/adressen"
hole --parallel --parallel-max 4 --config "$(pfad "$ARBEIT/adressen")" || echo "Nicht alle Dateien des Wetterdienstes sind da"

# 3. Umrechnen
if javac -encoding UTF-8 -d "$(pfad "$ARBEIT/klassen")" "$(pfad "$PROGRAMM")"; then
    java -cp "$(pfad "$ARBEIT/klassen")" envisionz.himmel.auszug.Wetterauszug "-roh:$(pfad "$ARBEIT/roh")" "-orte:$(pfad "$ORTE")" \
        "-ziel:$(pfad "$ARBEIT/neu")" "-zeit:$JETZT" || echo "Kein neues Wetter"
fi
while read -r n t; do
    cp "$ARBEIT/neu/wetter-$n.txt" "$ORDNER/wetter-$n.txt" && ZEIT[$n]=$t
done < <(lies "$ARBEIT/neu/wetter-stand.txt")

# 4. Was fehlt, von der laufenden Website
if [ -n "$SEITE" ] && hole --output "$ARBEIT/stand" "$SEITE/wetter-stand.txt"; then
    while read -r n t; do
        [ -z "${ZEIT[$n]:-}" ] && [ $((JETZT - t)) -lt 86400 ] || continue
        case $n in radar) K="radarauszug 1" ;; *) K="wetterort 1" ;; esac
        if hole --output "$ARBEIT/datei" "$SEITE/wetter-$n.txt" && [ "$(head -n 1 "$ARBEIT/datei")" = "$K" ]; then
            cp "$ARBEIT/datei" "$ORDNER/wetter-$n.txt"
            ZEIT[$n]=$t
            echo "$n bleibt beim Stand $(date -u -d "@$t" '+%Y-%m-%d %H:%M') UTC"
        fi
    done < <(lies "$ARBEIT/stand")
fi

if [ ${#ZEIT[@]} -gt 0 ]; then
    { echo "$KENNZEILE"; for n in "${!ZEIT[@]}"; do echo "$n=${ZEIT[$n]}"; done; } > "$ORDNER/wetter-stand.txt"
fi
echo "${#ZEIT[@]} Eintraege in $ORDNER/wetter-stand.txt"
exit 0
