# Eigener Server in der App

Einstellungen → **Eigener Server** zeigt alle Dienste, die von einem eigenen Server kommen können: Verkehrslage,
Autorouten, Luftbild, Innenraumkarten und DB-Echtzeit. Jeder Dienst behält seinen eigenen Bildschirm; ein Tipp auf den
Dienst öffnet ihn. Aufbau des Servers: [services/DEPLOY.md](../../services/DEPLOY.md).

Drei Wege führen zu denselben Einstellungen:

- **QR-Code** des Servers mit der Kamera-App scannen. Better Maps braucht dafür keine Kamera-Berechtigung.
- **Link kopieren** und „Einrichtungscode einfügen“ antippen. Nach dem Übernehmen leert die App die Zwischenablage.
- **Eine Adresse** und ein Token eintippen. Die App ergänzt `/traffic/`, `/route`, `/imagery`, `/indoor` und `/db`.

Vor jeder Änderung zeigt ein Dialog, welcher Server was bekommt und was ersetzt wird. „Übernehmen und einschalten“
schaltet die Dienste ein, „Nur speichern“ nicht. Zwei Ausnahmen: Das Luftbild ist eine Kartenebene und wird im
Ebenen-Menü eingeschaltet, und DB-Echtzeit braucht zusätzlich den Online-Fahrplan.

„Verbindung prüfen“ fragt jeden Server einmal an, mit Token, aber ohne deine Position.

## Format des Einrichtungscodes

`bettermaps://server-setup/1#<base64url ohne Auffüllzeichen>`, darin UTF-8-JSON:

```json
{
  "name": "Zuhause",
  "url": "https://maps.example.org",
  "token": "…",
  "services": {
    "route": {"url": "/route"},
    "traffic": {"url": "https://traffic.example.org/", "token": "…"}
  }
}
```

- Dienste: `traffic`, `route`, `imagery`, `indoor`, `db`. Fehlende Dienste bleiben, wie sie sind.
- `url` und `token` oben sind Vorgaben. Eine Dienst-Adresse mit `/` am Anfang wird an die gemeinsame Adresse gehängt;
  fehlt sie, gilt der übliche Pfad.
- Ein `token` beim Dienst hat Vorrang. Das gemeinsame Token bekommen nur Dienste mit derselben Herkunft (Schema, Host
  und Port) wie die gemeinsame Adresse, nie ein anderer Server.
- `traffic` braucht den Schrägstrich am Ende, die App sendet genau an diese Adresse.
- Unbekannte Schlüssel werden ignoriert. Eine höhere Versionsnummer lehnt die App ab („App aktualisieren“).
- Grenzen: Link 8192 Zeichen, Adresse und Token je 512, Name 40. Nur `https://`; `http://` nur im lokalen Netz.

## Sicherheit

- **Der Code ist ein Schlüssel.** Wer ihn sieht, hat die Token. Nicht als Bild verschicken, nach dem Einrichten
  schließen und am besten jedem Gerät ein eigenes Token geben, dann lässt sich eines einzeln sperren.
- **Jede Webseite kann so einen Link öffnen.** Deshalb ändert ein Link allein nichts; erst der Dialog tut es. Er warnt,
  wenn ein anderer Server als bisher eingetragen würde. Brich ab, wenn du den Code nicht selbst erzeugt hast.
- **Eine andere App kann `bettermaps://` ebenfalls anmelden** und den Link samt Token abfangen. Android prüft das bei
  eigenen Schemas nicht. Fragt Android beim Scannen, welche App den Link öffnen soll, obwohl nur Better Maps in Frage
  kommt: abbrechen, die fremde App prüfen und das Token sperren. Ganz vermeiden lässt es sich mit „Eine Adresse für
  alle Dienste“ und getipptem Token.
- Die App schreibt den Link nicht ins Log und zeigt ihn nicht in den zuletzt verwendeten Apps. Token stehen nur im
  privaten Speicher der App und in keiner Sicherung. Sie gelten nur für den Server, für den sie eingetragen wurden:
  Ändert sich die Adresse auf einen anderen Server, verwirft die App das Token.

## Zertifikate

Die App vertraut neben den Zertifikaten des Systems auch denen, die du selbst auf dem Handy installiert hast. Das
stammt aus CoMaps und bleibt, weil es ein eigener Server mit eigener CA braucht (siehe `services/DEPLOY.md`). Die
Kehrseite: Wer dir eine CA auf das Handy installiert, etwa eine Firma oder ein Filter-Programm, kann die Verbindungen
der App mitlesen, auch die Token. Installiere nur CAs, die du kennst. Mit einem öffentlichen Zertifikat brauchst du keine.
