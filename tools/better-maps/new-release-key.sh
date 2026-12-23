#!/usr/bin/env bash
# better-maps: erzeugt den eigenen Schlüssel, mit dem Release-APKs signiert werden. Einmal selbst ausführen.
#
# Schreibt außerhalb des Repos nach ~/.config/better-maps (oder nach dem angegebenen Verzeichnis):
#   better-maps-release.p12       der Keystore (PKCS#12, RSA 4096)
#   release-signing.properties    Pfad, Alias und zufälliges Passwort (Rechte 0600), liest android/app/build.gradle.kts
# Überschreibt nie etwas und zeigt das Passwort nicht an. Anleitung: docs/better-maps/SIGNIERSCHLUESSEL.md
#
# Aufruf:  tools/better-maps/new-release-key.sh [verzeichnis]
set -euo pipefail
umask 077

die() { echo "Fehler: $*" >&2; exit 1; }

case "${1:-}" in
  -h|--help) sed -n '2,/^set /{/^set /d;s/^# \{0,1\}//;p}' "${BASH_SOURCE[0]}"; exit 0 ;;
  -*) die "Unbekannte Option $1" ;;
esac
[[ $# -le 1 ]] || die "Höchstens ein Verzeichnis angeben"

dir="${1:-${XDG_CONFIG_HOME:-$HOME/.config}/better-maps}"
keytool="${BM_JAVA_HOME:-$HOME/java/jdk-21.0.12.1+1}/bin/keytool"
[[ -x "$keytool" ]] || keytool="$(command -v keytool)" || die "keytool nicht gefunden (JDK 21 installieren oder BM_JAVA_HOME setzen)"
export LC_ALL=C.UTF-8

mkdir -p -- "$dir"
dir="$(cd -- "$dir" && pwd -P)"
store="$dir/better-maps-release.p12"
props="$dir/release-signing.properties"
alias_name="better-maps-release"

for f in "$store" "$props"; do
  [[ ! -e "$f" && ! -L "$f" ]] || die "$f gibt es schon. Ein vorhandener Schlüssel wird nie ersetzt: ohne ihn lassen sich
installierte Apps nicht mehr aktualisieren. Es wurde nichts geändert."
done
if git -C "$dir" rev-parse --is-inside-work-tree >/dev/null 2>&1; then
  die "$dir liegt in einem Git-Repository. Der Schlüssel darf nicht eingecheckt werden; bitte ein anderes Verzeichnis wählen."
fi

tmp="$(mktemp -d "$dir/.new-key.XXXXXX")"
trap 'rm -rf -- "$tmp"' EXIT

# 256 Bit Zufall. Das Passwort steht nur in der Properties-Datei, nie in der Ausgabe oder in einer Befehlszeile.
password="$(od -An -N32 -tx1 /dev/urandom | tr -d ' \n')"
[[ ${#password} -eq 64 ]] || die "Kein Zufall aus /dev/urandom"

run_keytool() { BM_KEY_PASSWORD="$password" JAVA_TOOL_OPTIONS='' "$keytool" "$@"; }
run_keytool -genkeypair -storetype PKCS12 -keystore "$tmp/key.p12" -alias "$alias_name" \
  -keyalg RSA -keysize 4096 -sigalg SHA256withRSA -validity 18250 -dname "CN=Better Maps Release" \
  -storepass:env BM_KEY_PASSWORD -keypass:env BM_KEY_PASSWORD >"$tmp/log" 2>&1 \
  || { cat "$tmp/log" >&2; die "keytool konnte den Schlüssel nicht erzeugen"; }

fingerprint="$(run_keytool -list -v -keystore "$tmp/key.p12" -alias "$alias_name" -storepass:env BM_KEY_PASSWORD 2>/dev/null \
  | sed -n 's/^[[:space:]]*SHA256:[[:space:]]*//p' | head -n1)"
[[ -n "$fingerprint" ]] || die "Der neue Keystore ist nicht lesbar"

{
  echo "# better-maps: Schlüssel für Release-APKs. Geheim, nicht weitergeben, nicht einchecken."
  echo "# SHA-256 des Zertifikats: $fingerprint"
  echo "storeFile=better-maps-release.p12"
  echo "storePassword=$password"
  echo "keyAlias=$alias_name"
  echo "keyPassword=$password"
} >"$tmp/signing.properties"
chmod 600 "$tmp/key.p12" "$tmp/signing.properties"

# ln scheitert, wenn das Ziel inzwischen existiert (anders als mv).
ln -- "$tmp/key.p12" "$store" || die "$store konnte nicht angelegt werden"
ln -- "$tmp/signing.properties" "$props" || { rm -f -- "$store"; die "$props konnte nicht angelegt werden"; }

cat <<EOF
Neuer Release-Schlüssel angelegt:
  $store
  $props   (enthält das Passwort)

SHA-256 des Zertifikats (nicht geheim, zum Vergleichen notieren):
  $fingerprint

JETZT SICHERN: Beide Dateien zusammen an einen zweiten, verschlüsselten Ort kopieren, z. B. als Anhang in den
Passwortmanager oder auf einen verschlüsselten USB-Stick. Gehen sie verloren, kann keine installierte App mehr
aktualisiert werden (nur deinstallieren und neu installieren). Wer sie hat, kann Updates in deinem Namen signieren.
EOF
[[ "$dir" == "${XDG_CONFIG_HOME:-$HOME/.config}/better-maps" ]] || cat <<EOF

Der Schlüssel liegt nicht am Standardort. Beim Bauen angeben:
  export BM_RELEASE_SIGNING_FILE='$props'
EOF
echo
echo "Vor dem ersten Einspielen auf dem Handy: docs/better-maps/SIGNIERSCHLUESSEL.md lesen (Daten sichern)."
