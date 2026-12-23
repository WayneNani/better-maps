# DB-Overlay (better-maps, DB-Echtzeit, inoffiziell)

Kleiner eigener Server, der der App Abfahrten und Zugläufe **von DB-Zügen aus den Schnittstellen der DB-Navigator-App**
liefert. Die App legt diese Daten über die Ergebnisse von Transitous (MOTIS mit DELFI-GTFS und DELFI-GTFS-RT), wo DB
mehr weiß: kurzfristige Fahrplanänderungen, Gleiswechsel, Ausfälle und Prognosen, die DELFI nicht (rechtzeitig)
erreichen.

Auslöser: Am 26.11.2026 zeigte die App den ICE 523 (Dortmund → Nürnberg) in Siegburg/Bonn um 05:45 (Fahrplan,
`realTime=false`), DB Navigator und Öffi um 06:00. Öffi holt DB-Daten aus denselben App-Schnittstellen.

```
App ──HTTPS──► Reverse Proxy (TLS) ──► db-overlay (Go: Token, Ratenlimit, Caches) ──HTTPS──► app.services-bahn.de/mob
```

## Wichtig: inoffiziell, ohne Erlaubnis, jederzeit abschaltbar

- Die Endpunkte `app.services-bahn.de/mob/…` („vendo/movas“) sind **keine offizielle, dokumentierte API**. Sie gehören
  zur DB-Navigator-App. Streng genommen braucht ihre Nutzung eine **Erlaubnis der DB**, die es hier nicht gibt
  (so auch die Bibliothek `db-vendo-client`). Die DB kann sie jederzeit ändern oder sperren.
- **Die DB sperrt Fremd-Clients aktiv.** Seit 2026 antwortet ihr CDN (Akamai) vielen Clients mit
  `HTTP 452 {"code":"OPS_BLOCKED"}` oder „Access Denied“, erkennbar am TLS-Fingerabdruck (Node.js, curl/OpenSSL,
  teils ganze Hosting-Netze; siehe Issues #46/#50 von db-vendo-client). Beim Test am 03.12.2026 war **curl gesperrt,
  der Go-Standard-Client nicht**.
- Dieser Dienst **umgeht keine Sperre**: Go-Standard-HTTP/TLS ohne Änderungen, ehrlicher User-Agent
  (`better-maps-db-overlay/1.0 (self-hosted; unofficial client)`, ohne persönliche Daten; die Konfiguration lehnt
  App- und Browser-User-Agents ab), keine Fingerabdruck-Tricks, keine Browser-Automatisierung, keine App-Header
  (`X-Device-*`, Instana). Sperrt die DB den Dienst, pausiert er (1 h, dann länger, bis 12 h) und die App zeigt
  stillschweigend wieder nur Transitous. **Bitte den Dienst nicht so ändern, dass er Sperren umgeht.**
- In der App heißt die Einstellung deshalb „DB-Echtzeit (inoffiziell)“, ist aus, bis man Server und Token einträgt,
  und erklärt, dass sie jederzeit aufhören kann zu funktionieren.

## Warum Go und nicht Node mit db-vendo-client

Gebraucht werden nur vier Anfragen (Abfahrtstafel, Zuglauf, Ortssuche, Umkreissuche). Dafür ist ein kleiner
Go-Client wartbarer als ein Node-Dienst:

- wie alle anderen Dienste hier: nur Go-Standardbibliothek, distroless-Image ohne Shell, `bm.sh go-test`, dieselben
  Pakete für Tokens, Ratenlimit und Log-Bereinigung; kein npm-Abhängigkeitsbaum (luxon, qs, cross-fetch, …), der
  gepflegt und geprüft werden müsste;
- alle Antworten werden in eigene, kleine Typen übersetzt und mit aufgezeichneten Antworten getestet
  (`internal/vendo/testdata`), ohne Anfrage an die DB;
- Node (OpenSSL) wird laut den Issues von db-vendo-client von der DB per TLS-Fingerabdruck gesperrt; die dort
  eingebauten Gegenmaßnahmen (Cipher-Reihenfolge u. ä.) sind genau das Umgehen von Sperren, das dieser Dienst nicht will.

Nachteil: Ändert die DB ihre Formate, bekommt man die Korrektur nicht mit einem `npm update`, sondern muss
`internal/vendo` anpassen. Vorlage für Anfrageformate und Feldnamen war
[db-vendo-client](https://github.com/public-transport/db-vendo-client) **v6.11.3** (Lizenz **ISC**, Profil `dbnav`,
Doku `docs/db-apis.md`, Mitschnitte in `docs/dumps`); es wird kein Code der Bibliothek verwendet. Die Mitschnitte
in `internal/vendo/testdata` stammen aus wenigen eigenen Anfragen vom 03.12.2026 (siehe dortige README).

## Schnittstelle für die App

Alle `/v1`-Endpunkte brauchen `Authorization: Bearer <token>` und kennen nur `GET`/`HEAD`. Zeiten sind RFC 3339 mit
Offset (wie die DB sie liefert, `+01:00`/`+02:00`).

| Endpunkt | Zweck |
|---|---|
| `GET /v1/departures?eva=…` oder `?name=…&lat=…&lon=…` `[&when=…][&duration=…]` | Abfahrten einer Station ab `when` (Standard jetzt) für `duration` Minuten (≤ 60, eine DB-Tafel umfasst eine Stunde) |
| `GET /v1/trip?train=ICE%20523&date=2026-11-26&time=2026-11-26T05:45:00%2B01:00&name=Siegburg%2FBonn&lat=50.7936&lon=7.2034` | Zuglauf eines Zugs, gefunden an einer Station: Nummer (`train` wie „ICE 523“, „RE 5 (10512)“ oder `number=523`, optional `category=ICE`), Starttag `date`, Fahrplanzeit `time` an der Station laut App |
| `GET /v1/trip?id=<DB-Fahrt-Id>` | Zuglauf direkt (Id aus `departures[].tripId`) |
| `GET /v1/station?eva=…` oder `?name=…&lat=…&lon=…` | DB-Station (EVA-Nummer) einer Haltestelle |
| `GET /v1/status` | Zustand der DB-Verbindung (`ok`/`paused` mit Grund und Ende), Anfragen, Fehler, Cache-Treffer |
| `GET /healthz` | `ok`, ohne Token und ohne Inhalt |
| `GET /readyz` | ohne Token: `200 ok` oder `503 paused`, solange Anfragen an die DB pausieren (fragt die DB nicht) |

Antworten (gekürzt):

```json
{"station": {"eva": "8005556", "name": "Siegburg/Bonn", "lat": 50.794052, "lon": 7.202616},
 "departures": [{"tripId": "2|#VN#1#…", "line": "ICE 523", "category": "ICE", "number": "523", "product": "ICE",
   "direction": "Nürnberg Hbf", "date": "2026-11-26", "stop": {"eva": "8005556", "name": "Siegburg/Bonn"},
   "plannedTime": "2026-11-26T06:00:00+01:00", "time": "2026-11-26T06:02:00+01:00",
   "plannedPlatform": "1", "platform": "2", "remarks": ["Abweichende Abfahrtszeit"]}],
 "source": "DB Navigator (inoffiziell)"}

{"trip": {"id": "2|#VN#1#…", "line": "ICE 523", "category": "ICE", "number": "523", "direction": "Nürnberg Hbf",
   "operator": "DB Fernverkehr AG", "date": "2026-11-26", "remarks": ["Bauarbeiten …"],
   "stops": [{"station": {"eva": "8005556", "name": "Siegburg/Bonn", "lat": 50.794052, "lon": 7.202616},
              "plannedArrival": "…", "arrival": "…", "plannedDeparture": "2026-11-26T06:00:00+01:00",
              "departure": "2026-11-26T06:02:00+01:00", "plannedPlatform": "1", "platform": "2",
              "cancelled": false, "additional": false}]},
 "stationStop": 3, "source": "DB Navigator (inoffiziell)"}
```

- `plannedTime`/`planned*` ist der **aktuelle Fahrplan der DB** (mit kurzfristigen Änderungen), `time`/`arrival`/
  `departure` die Prognose (fehlt ohne Echtzeitdaten). `platform` steht nur bei einem Gleiswechsel.
- `cancelled` erkennt der Dienst an den Echtzeit-Notizen der DB („Halt entfällt“, „Stop cancelled“, „Fahrt fällt
  aus“, Schlüssel `text.realtime.stop.cancelled`); ein Zug ist ausgefallen, wenn alle Halte entfallen.
- `remarks` sind Echtzeit- und Störungsmeldungen, keine Zugattribute (WLAN, Fahrrad …).
- Fehler: `400 bad_request` (mit festem `message`), `401`, `404 not_found` (Station oder Zug unbekannt),
  `405`, `429` (Ratenlimit des Geräts), `502 upstream_error`, `503 upstream_unavailable` (DB sperrt/pausiert, mit
  `Retry-After`) oder `503 upstream_busy` (globales Limit). Die App fällt in allen Fällen still auf Transitous zurück.

### Zuordnung (Matching)

- **Station**: Name und Koordinaten der DELFI-Haltestelle aus Transitous → DB-Umkreissuche (1,5 km, nur
  Schienenverkehr), sonst DB-Namenssuche. Bewertet werden Namensähnlichkeit (normalisiert: „Hauptbahnhof“ = „Hbf“,
  Umlaute, Klammern, Reihenfolge), Entfernung, Schienenprodukte und siebenstellige DB-Nummern (80xxxxx); so gewinnt
  „Siegburg/Bonn“ (8005556) gegen die Bushaltestelle „Bahnhof, Siegburg“ 25 m daneben. Ergebnis 7 Tage im Cache
  (Schlüssel: normalisierter Name + Koordinaten auf ~100 m).
- **Zug**: Abfahrtstafel ab 20 Minuten vor der Fahrplanzeit der App (deckt −20 … +35 min ab), sonst die Stunde
  danach; Treffer bei gleicher Zugnummer (ohne führende Nullen; die DB liefert sie in `zugnummer`, die Fahrt-Id
  enthält bei S-Bahnen die Linie), Starttag höchstens einen Tag auseinander (Züge über Mitternacht) und
  DB-Plan höchstens 90 Minuten von der App-Zeit entfernt; bei mehreren gewinnt die nächste Zeit, eine passende
  Gattung entscheidet Gleichstände. Dann Zuglauf per Fahrt-Id.

## Höflichkeit gegenüber der DB

- **Globales Limit** für alle Geräte zusammen: 30 Anfragen/Minute, bis zu 10 auf einmal (`DBO_UPSTREAM_PER_MINUTE`,
  höchstens 120 erlaubt; db-vendo-client nennt ~60/min je IP als DB-Grenze). Reicht das nicht, wartet eine
  Anfrage höchstens 2 s, sonst `503 upstream_busy`.
- **Pausen**: Sperre (`OPS_BLOCKED`) → 1 h, verdoppelt bis 12 h; `429` → `Retry-After`, mindestens 1 min, bis
  15 min; 3 Fehler in Folge (5xx, Zeitüberschreitung, Netz) → 30 s bis 10 min. Ein Erfolg setzt zurück. Während
  einer Pause geht keine Anfrage an die DB.
  Eine Pause verdoppelt sich nur, wenn die DB nach ihrem Ende wieder ablehnt; Antworten auf Anfragen, die beim Beginn
  der Pause schon unterwegs waren, verdoppeln und verkürzen sie nicht (ein längeres `Retry-After` gilt trotzdem).
- **Faire Verteilung**: Fragen mehrere Geräte innerhalb von 2 Minuten, bleibt ein Drittel des globalen Limits für die
  anderen frei, wenn ein Gerät (Token) seinen Anteil aufgebraucht hat. Ein Gerät allein bekommt das volle Limit.
- **Caches** im Speicher: Abfahrtstafeln je Station und 5-Minuten-Slot 45 s, Zugläufe 45 s, Stationen 7 Tage
  (unbekannte 1 h). Gleichzeitige gleiche Anfragen mehrerer Geräte werden zu **einer** DB-Anfrage zusammengefasst.
  Eine abgebrochene App-Anfrage bricht die DB-Anfrage nicht ab (andere warten evtl. darauf).
- Zeitlimit je DB-Anfrage 10 s, Antworten höchstens 8 MB.
- Die App fragt nur bei Bedarf: sichtbare Abfahrten einer Station, geöffnete Verbindungsliste bzw. -details, nur
  für Züge von DB-Unternehmen; sie fasst gleiche Züge zusammen, cacht 60 s und bricht beim Verlassen ab.

## Sicherheit und Datenschutz

- **Token pro Gerät** wie bei den anderen Diensten: Der Server kennt nur SHA-256-Hashes
  (`~/.config/bettermaps-db-overlay/tokens`, Rechte 600), vergleicht in konstanter Zeit, liest die Datei nach
  ≤ 30 s bzw. bei `SIGHUP` neu. Ratenlimit je Token 120/min (Burst 60), Fehlversuche global ≤ 5/s.
- **Logs**: nur Methode, Pfadklasse (`departures`/`trip`/`station`/`status`/`other`), Status, Dauer, Bytes, Label des
  Tokens und ein Grund (`not_found`, `paused_blocked` …). Nie Tokens, Stationen, Züge, Zeiten oder IP-Adressen; aus
  Fehlermeldungen werden URLs (mit Fahrt-Ids) und IPs entfernt.
- **Was die DB sieht**: die IP des Servers (nicht die des Handys), Stationen und Züge, die Geräte ansehen (über alle
  Geräte gemischt und gecacht), einen zufälligen `X-Correlation-ID` je Anfrage. Keine Konten, keine Geräte-Ids.
- **Container**: ohne Capabilities, `no-new-privileges`, schreibgeschütztes Dateisystem, 128 MB, 1 CPU, distroless
  ohne Shell. Braucht ausgehend nur HTTPS zu `app.services-bahn.de`; lauscht standardmäßig auf `127.0.0.1:18500`.

## Schnellstart

Voraussetzung: Podman mit `podman-compose` (in einer Distrobox über `distrobox-host-exec`; Go nur für
`new-token.sh` und die Tests).

```sh
cd services/db-overlay
scripts/new-token.sh pixel            # Token für ein Gerät anlegen, wird einmal angezeigt
scripts/run.sh                        # Server starten (baut das Image beim ersten Mal)
DBO_TOKEN=... scripts/smoke.sh        # Test: 401/404/400, dann Köln Hbf live (≈ 4 Anfragen an die DB)
scripts/stop.sh
```

Tests ohne DB: `tools/better-maps/bm.sh go-test services/db-overlay`.

### App einrichten

Einstellungen → Öffentlicher Verkehr → **DB-Echtzeit (inoffiziell)**: einschalten, Server-Adresse (z. B.
`https://maps.example.org/db`, im Emulator `http://10.0.2.2:18500`) und Token eintragen. `http://` geht nur für
lokale Adressen. Das Token ist an Schema, Host und Port gebunden (wie beim TraFF-Token): eine andere Adresse
löscht es. Die App zeigt geänderte Zeiten mit „DB“-Hinweis, „Fahrplan geändert: 06:00 statt 05:45“ und
„Anschluss gefährdet/verpasst laut DB“ (siehe App-Code `app.organicmaps.sdk.transit.db`).

## Dauerbetrieb

Eigenständig: `systemd/bettermaps-db-overlay.service` nach `~/.config/systemd/user/` kopieren, Pfad anpassen,
`systemctl --user enable --now bettermaps-db-overlay`.

### Homelab-VM (zusammen mit den anderen Diensten, siehe `services/DEPLOY.md`)

Was die VM zusätzlich braucht (nicht im Homelab-Repo umgesetzt):

1. **Quadlet** `bettermaps-db-overlay.container`, Einstellungen wie `compose.yaml`:

   ```ini
   [Container]
   Image=localhost/bettermaps-db-overlay:latest
   PublishPort=127.0.0.1:18500:8080
   Environment=DBO_TOKENS_FILE=/config/tokens/tokens DBO_UPSTREAM_PER_MINUTE=30 DBO_LOG_LEVEL=info
   Volume=/etc/bettermaps/db-overlay:/config/tokens:ro,Z
   ReadOnly=true
   DropCapability=ALL
   NoNewPrivileges=true
   PodmanArgs=--memory=128m --cpus=1
   # Ausgehend HTTPS zu app.services-bahn.de; kein internes Netz nötig.

   [Service]
   Restart=on-failure
   ```

   Token-Datei `/etc/bettermaps/db-overlay/tokens`, das **Verzeichnis** einhängen; unter rootful Podman
   `0640 root:65532` (das Image läuft als 65532). Image bauen: `podman build -t bettermaps-db-overlay -f Containerfile .`
2. **Caddy** in der VM: Pfad `/db` auf den Dienst, Präfix entfernen, kein Zugriffslog (Stationen und Zeiten
   stehen in der Query):

   ```caddyfile
   handle_path /db/* {
   	reverse_proxy 127.0.0.1:18500
   }
   ```
3. **Firewall**: ausgehend 443 zu `app.services-bahn.de` (Akamai, wechselnde IPs → per Name/Proxy, nicht per IP).
4. Monitor auf `GET /db/readyz` (`503 paused`, wenn die DB sperrt oder ausfällt); `GET /db/v1/status` (mit Token) zeigt, ob die DB den Dienst sperrt.

Ressourcen: ~10–20 MB RAM, Caches begrenzt auf 5000 Einträge je Art. Keine Daten auf der Platte, kein Backup nötig
(außer der Token-Datei).

## Grenzen

- Nur was DB Navigator kennt; die App überlagert nur Züge von DB-Unternehmen (Agentur „DB …“, S-Bahn
  Berlin/Hamburg), die sie in Transitous findet. Bei Transitous fehlende Fahrten (z. B. ein Ersatzbus) fehlen
  weiterhin.
- Eine DB-Tafel umfasst eine Stunde; liegt die DB-Planzeit mehr als ~35 min hinter der Transitous-Zeit, braucht die
  Suche eine zweite Tafel, ab 90 min wird nicht mehr zugeordnet.
- Sprache der Meldungen: `DBO_LANGUAGE` (Standard `en,de` wie die App; mit nur `de` antwortete die Tafel beim Test
  einmal mit `500 FATAL`).
- Kein Ersatz für offizielle Daten: Erlaubnis der DB fehlt, Formate und Sperren können sich ohne Vorwarnung ändern.
