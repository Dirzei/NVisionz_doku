#!/usr/bin/env bash
# bahnen-taeglich.sh ORDNER -- frische Bahnelemente fuer die Satellitenseite (NEU 2026-12-30)
#
# Laeuft im Repo der Website (Arbeitsablauf daten-stuendlich.yml), nicht im Arbeitsbereich: dort macht dasselbe
# envisionz.apps.satelliten.Bahnauszug. ORDNER ist schule/ der Website. Regeln von CelesTrak
# (https://celestrak.org/usage-policy.php): jede Gruppe hoechstens alle zwei Stunden, CSV, Schluss nach der ersten Antwort
# ausser 200. Was sich nicht holen laesst, bleibt, wie es war; zuerst zaehlt der Stand der laufenden Website.
set -u
ORDNER=${1:?Aufruf: bahnen-taeglich.sh ORDNER}
SEITE=${SEITE:-}
QUELLE=${QUELLE:-https://celestrak.org}
PAUSE=${PAUSE:-2}
ABSTAND=${ABSTAND:-7200}   # Sekunden; der stuendliche Arbeitsablauf setzt 20 Stunden, damit es bei einem Abruf am Tag bleibt
GRUND="gps-ops galileo glo-ops beidou stations"
GRUPPEN="visual starlink oneweb kuiper qianfan hulianwang sbas weather resource sar geo last-30-days fengyun-1c-debris iridium-33-debris cosmos-2251-debris"
SPALTEN="OBJECT_NAME,OBJECT_ID,EPOCH,MEAN_MOTION,ECCENTRICITY,INCLINATION,RA_OF_ASC_NODE,ARG_OF_PERICENTER,MEAN_ANOMALY,NORAD_CAT_ID,BSTAR,MEAN_MOTION_DOT"
KENNZEILE="bahnauszug 1"
JETZT=$(date +%s)
ARBEIT=$(mktemp -d)
declare -A ZEIT=()   # leer, nicht ungesetzt: sonst bricht set -u beim Zaehlen ab

lies() {   # Standdatei -> Zeilen "name zeit"
    [ "$(head -n 1 "$1" 2>/dev/null | tr -d '\r')" = "$KENNZEILE" ] || return 0
    tr -d '\r' < "$1" | grep -E '^[a-z0-9-]+=[0-9]{10}$' | tr '=' ' '
}

hole() {   # Adresse Datei -> 0 nur bei Antwort 200
    local s
    s=$(curl --silent --show-error --compressed --max-time 60 --output "$2" --write-out '%{http_code}' "$1") || return 1
    [ "$s" = 200 ] || { echo "Antwort $s: $1"; return 1; }
}

kuerze() {   # CSV -> nur die noetigen Spalten; Fehler, wenn eine fehlt oder nichts uebrig bleibt
    tr -d '\r' < "$1" | awk -F, -v s="$SPALTEN" '
        NR == 1 { n = split(s, w, ","); for (i = 1; i <= NF; i++) k[$i] = i; for (i = 1; i <= n; i++) if (!(w[i] in k)) { f = 1; exit 1 }; b = NF; print s; next }
        NF == b { z = $(k[w[1]]); for (i = 2; i <= n; i++) z = z "," $(k[w[i]]); print z; m++ }
        END { exit (f || !m) ? 1 : 0 }'
}

while read -r n t; do ZEIT[$n]=$t; done < <(lies "$ORDNER/bahnen-stand.txt")

# 1. Was die laufende Website schon juenger hat
if [ -n "$SEITE" ] && hole "$SEITE/bahnen-stand.txt" "$ARBEIT/stand"; then
    while read -r n t; do
        [ "$t" -gt "${ZEIT[$n]:-0}" ] || continue
        if hole "$SEITE/bahnen-$n.txt" "$ARBEIT/datei"; then
            mv "$ARBEIT/datei" "$ORDNER/bahnen-$n.txt"
            ZEIT[$n]=$t
        fi
    done < <(lies "$ARBEIT/stand")
fi

# 2. Was aelter als ABSTAND ist, neu; beim ersten Fehler ist Schluss
frage() {   # Gruppe Zieldatei
    sleep "$PAUSE"
    hole "$QUELLE/NORAD/elements/gp.php?GROUP=$1&FORMAT=csv" "$ARBEIT/roh" || { echo "Abruf beendet bei $1"; return 1; }
    kuerze "$ARBEIT/roh" > "$2" || { echo "$1: keine Bahnelemente"; return 2; }
}
alt() { [ $((JETZT - ${ZEIT[$1]:-0})) -ge "$ABSTAND" ]; }

weiter=ja
if alt auszug; then
    ganz=ja
    : > "$ARBEIT/auszug"
    for g in $GRUND; do
        frage "$g" "$ARBEIT/teil"
        r=$?
        [ $r = 0 ] || ganz=nein
        [ $r = 1 ] && { weiter=nein; break; }
        [ $r = 0 ] && if [ -s "$ARBEIT/auszug" ]; then tail -n +2 "$ARBEIT/teil" >> "$ARBEIT/auszug"; else cat "$ARBEIT/teil" > "$ARBEIT/auszug"; fi
    done
    [ $ganz = ja ] && mv "$ARBEIT/auszug" "$ORDNER/bahnen-auszug.txt" && ZEIT[auszug]=$JETZT
fi
for g in $GRUPPEN; do
    [ $weiter = ja ] || break
    alt "$g" || continue
    frage "$g" "$ARBEIT/teil"
    case $? in
        0) mv "$ARBEIT/teil" "$ORDNER/bahnen-$g.txt"; ZEIT[$g]=$JETZT ;;
        1) weiter=nein ;;
    esac
done

if [ ${#ZEIT[@]} -gt 0 ]; then
    { echo "$KENNZEILE"; for n in "${!ZEIT[@]}"; do echo "$n=${ZEIT[$n]}"; done; } > "$ORDNER/bahnen-stand.txt"
fi
echo "${#ZEIT[@]} Eintraege in $ORDNER/bahnen-stand.txt"
