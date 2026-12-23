# Datenschutz in Better Maps

Better Maps funktioniert ohne Internetverbindung. Es gibt keine Werbung, keine Analyse-Werkzeuge und kein Konto bei
Better Maps. Die App sendet nur dann Daten, wenn du eine der folgenden Funktionen nutzt. Online-Funktionen, die über
den Kartendownload hinausgehen, sind ausgeschaltet, bis du sie in den Einstellungen oder im jeweiligen Dialog
einschaltest, und lassen sich dort jederzeit wieder abschalten.

| Funktion | Was gesendet wird | Empfänger | Standard |
|---|---|---|---|
| Karten herunterladen und aktualisieren | Name und Version der Kartendatei | Kartenserver von CoMaps | beim Herunterladen |
| Öffentlicher Verkehr (Verbindungen, Abfahrten) | Start, Ziel bzw. Haltestellenposition, gewünschte Zeit, Optionen | [Transitous](https://transitous.org) oder ein selbst eingetragener MOTIS-Server | aus |
| Online-Suche | Suchbegriff, auf etwa 1 km gerundete Position, Sprache | [Photon](https://photon.komoot.io) oder ein selbst eingetragener Server | aus |
| Verkehrslage | Kartenausschnitte (Bounding-Boxen) der geladenen Regionen, anonyme Abo-Kennung | der eingetragene TraFF-Server (voreingestellt: `api.dev.traffxml.org`) | aus |
| Autorouten vom eigenen Server | Genaue Koordinaten von Start, Zwischenzielen und Ziel, bei jeder Berechnung einer langen Autoroute | dein eigener Routing-Server | aus |
| Luftbild | Die Kacheln des sichtbaren Kartenausschnitts und eines Rands darum, der Ausschnitt für die Quellenangabe | dein eigener Luftbild-Server | aus |
| Innenraumkarten | Beim nahen Heranzoomen der gerundete Kartenausschnitt, dazu die Kennung der geöffneten Gebäude | dein eigener Innenraumkarten-Server | aus |
| DB-Echtzeit (inoffiziell) | Name und Position der angesehenen Haltestellen, Zugnummern und Zeiten der angesehenen Verbindungen | dein eigener DB-Server, der sie ohne deine IP-Adresse an die DB weitergibt | aus |
| Beitrag zur Stauerkennung | Pro 15 Minuten höchstens 12 Meldungen „Abschnitt (≈ 200 m), Geschwindigkeitsklasse (verrauscht), Zeitfenster“, ohne Kennung, Anfang und Ende jeder Fahrt abgeschnitten, verschlüsselt über Oblivious HTTP | Relay und Aggregations-Server (siehe [Design](docs/CROWD_TRAFFIC_PRIVACY.md)) | aus |
| OpenStreetMap bearbeiten | Deine Änderungen und dein OSM-Konto | openstreetmap.org | nur nach Anmeldung |

Jeder Server sieht bei einer Anfrage technisch bedingt deine IP-Adresse. Die Server von Better Maps
(`services/traff-server`, `services/crowd-traffic`) speichern keine IP-Adressen und keine einzelnen Meldungen; bei den
Diensten Dritter gelten deren Datenschutzbestimmungen.

## Eigener Server

Für die Dienste vom eigenen Server gibt es keine voreingestellte Adresse. Ohne Eintrag wird nichts gesendet.

- Jede Anfrage enthält das **Zugangs-Token**, das du für diesen Server eingetragen hast. Hat jedes Gerät ein eigenes
  Token, kann der Server die Geräte daran unterscheiden. Die App sendet ein Token nur an den Server, für den es
  eingetragen wurde.
- „Verbindung prüfen“ sendet das Token, aber keine Position.
- Steht vor dem Server ein Dienst wie Cloudflare, sieht dieser die Anfragen im Klartext, auch Koordinaten und Token.
  Welche Stelle was sieht, beschreibt [services/DEPLOY.md](services/DEPLOY.md).
- `http://` ohne Verschlüsselung erlaubt die App nur für Adressen im lokalen Netz.

## Was auf dem Gerät liegt

Diese Daten liegen im privaten Speicher der App. Andere Apps kommen nicht heran; mit der App werden sie gelöscht.

- **Gespeicherte Verbindungen** (bis zu 100) mit Orten und Zeiten
- **Fahrzeug und Lade-Einstellungen** für die Ladeplanung
- **Zugangs-Token und Server-Adressen**
- **Luftbild-Kacheln**, höchstens 30 Tage und 200 MB. Sie zeigen, welche Gegenden du angesehen hast.
- **Innenraumkarten** der zuletzt angesehenen Gebäude, höchstens 40 Gebäude und 30 MB

## Sicherungen

- Die **Android-Sicherung** (Google-Konto oder Gerätewechsel) enthält nur Favoriten, Tracks und die Datei
  `settings.ini` mit allgemeinen Einstellungen, darunter die Adresse des Verkehrsservers. Token, gespeicherte
  Verbindungen, Fahrzeugdaten und Kacheln gehören nicht dazu.
- Die **Sicherung in einen Ordner** enthält deine Favoriten und Tracks.
- Der **Export „Verbindungen, Fahrzeug und Optionen“** entsteht nur, wenn du ihn auslöst. Die Datei ist
  unverschlüsselt und enthält Orte und Zeiten deiner gespeicherten Verbindungen, aber keine Token und keine
  Server-Adressen.

Fehlerberichte werden nur auf deinen Wunsch erstellt und über die Teilen-Funktion deines Geräts an eine App deiner
Wahl übergeben.
