Test fixtures of the DB Navigator ("vendo/movas") endpoints. Tests never contact DB.

Recorded on 2026-12-03 from app.services-bahn.de/mob (trimmed with a script: fewer board rows, no polylines,
positions or occupancy):

- `board_koeln.json`      POST bahnhofstafel/abfahrt, Köln Hbf, about 23:45 (ICE 22, NX RE1, S-Bahn, SEV bus "Bus RE6")
- `zuglauf_ice22.json`    GET zuglauf/{id}, ICE 22 Frankfurt -> Dortmund (platform change 6 -> 11 in Frankfurt)
- `nearby_siegburg.json`  POST location/nearby, rail products, 800 m around Siegburg/Bonn
- `search_siegburg.json`  POST location/search "Siegburg/Bonn"
- `ops_blocked.json`      HTTP 452 answer when DB blocks a client (see README of the service)
- `fatal.json`            HTTP 500 answer of the board for a request it does not accept

Synthetic, derived from the recorded shapes (the case that motivated the service: ICE 523 on 2026-11-26, Transitous
05:45 at Siegburg/Bonn without realtime, DB 06:00):

- `board_siegburg_ice523.json`  ICE 523 planned 06:00, realtime 06:02, platform 1 -> 2; a cancelled S19 stop; a SEV bus
- `zuglauf_ice523.json`         its run with a cancelled stop (Köln/Bonn Flughafen) and a construction notice
