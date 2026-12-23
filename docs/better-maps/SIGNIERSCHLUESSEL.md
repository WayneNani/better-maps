# Eigener Signierschlüssel für Release-APKs

Release-APKs brauchen einen eigenen Schlüssel. Ohne ihn bricht der Build ab. Früher wurde stillschweigend mit dem
Debug-Schlüssel aus dem Repo signiert. Der ist öffentlich: Damit könnte jeder ein „Update“ bauen, das Android über
deine App installiert und das an alle ihre Daten kommt, auch an die Server-Token.

## Einmal einrichten

```sh
tools/better-maps/new-release-key.sh
```

Das Skript schreibt nach `~/.config/better-maps` (außerhalb des Repos) den Schlüssel `better-maps-release.p12` und
`release-signing.properties` mit einem zufälligen Passwort. Es überschreibt nie etwas, zeigt das Passwort nicht an und
gibt den Fingerabdruck des Zertifikats aus.

**Sichere beide Dateien sofort**, z. B. als Anhang im Passwort-Manager oder auf einem verschlüsselten Stick. Ohne sie
kannst du die installierte App nie mehr aktualisieren, nur noch deinstallieren und neu installieren.

## Bauen

| Befehl | Ergebnis |
|---|---|
| `bm.sh android-release-phone` | APK nur für das Handy (arm64) |
| `bm.sh android-release-emulator` | derselbe Build für den Emulator (x86_64), zum Testen vor dem Handy |
| `bm.sh android-release` | APK für beide |

`-PallowDebugSigning` hinter dem Befehl erlaubt ohne eigenen Schlüssel weiter den Debug-Schlüssel. Die Version endet
dann auf `-debugsigned`. Nur für Tests im Emulator, nicht für das Handy.

Der Schlüssel darf auch woanders liegen: `-PreleaseSigningFile=<datei>` oder `BM_RELEASE_SIGNING_FILE=<datei>` zeigt auf
die Properties-Datei.

## Wechsel auf dem Handy

Android aktualisiert eine App nur mit demselben Schlüssel. Für den Wechsel musst du die alte App einmal
**deinstallieren**. Dabei gehen alle Daten der App verloren: Favoriten, Tracks, gespeicherte Verbindungen, Fahrzeug,
Einstellungen, Server-Token und heruntergeladene Karten.

Diese Reihenfolge rettet, was sich retten lässt. Schritt 1 geht erst mit einer App-Version, die Verbindungen, Fahrzeug und Optionen
exportieren kann. Sie muss noch mit dem **alten** Schlüssel über die alte App installiert werden
(`bm.sh android-release-phone -PallowDebugSigning`, ein letztes Mal).

1. **In der alten App sichern** (Einstellungen → Speicherverwaltung → Favoriten sichern):
   - *Favoriten und Tracks*: Ordner wählen und „Sicherung jetzt erstellen“. Es entsteht ein Ordner `backup_<Datum>` mit einer
     `.kmz`-Datei. Er darf nicht im Ordner der App liegen.
   - *Verbindungen, Fahrzeug und Optionen*: „In eine Datei exportieren“, z. B. nach Downloads. Die Datei ist lesbar und
     enthält Orte und Zeiten deiner gespeicherten Verbindungen, also danach löschen. Token und Server-Adressen stehen
     nicht darin.
2. **Prüfen**, dass beide Dateien da und nicht leer sind, und am besten auf den Rechner kopieren.
3. **Server**: Einrichtungscode bereithalten (siehe [Eigener Server](EIGENER_SERVER.md)). Am besten gleich ein neues
   Token erzeugen und das alte sperren.
4. **Alte App deinstallieren**, neue APK installieren, Karten herunterladen.
5. **Wiederherstellen**:
   - Die `.kmz`-Datei in der Dateien-App antippen und mit Better Maps öffnen.
   - Einstellungen → Speicherverwaltung → Favoriten sichern → „Aus einer Datei importieren“.
   - Den QR-Code des Servers scannen oder den Link unter Einstellungen → Eigener Server einfügen.

Von Hand neu einzustellen sind: Darstellung und Navigation, der Online-Fahrplan und die Online-Suche (sie fragen neu
um Erlaubnis), die Anmeldung bei OpenStreetMap und der Ordner für die automatische Sicherung.
