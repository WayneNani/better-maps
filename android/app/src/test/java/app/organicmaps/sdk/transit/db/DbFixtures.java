package app.organicmaps.sdk.transit.db;

import static app.organicmaps.sdk.transit.TransitTestData.leg;
import static app.organicmaps.sdk.transit.TransitTestData.place;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.sdk.transit.TransitLeg;
import app.organicmaps.sdk.transit.TransitMode;
import app.organicmaps.sdk.transit.TransitPlace;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The case that motivated the DB overlay: ICE 523 Dortmund -> Nürnberg on 2026-11-26. In Transitous (DELFI GTFS, no
 * realtime) the train is 15 minutes earlier than at DB: Köln Hbf 05:15, Siegburg/Bonn 05:43/05:45. DB has the
 * short-notice timetable change: Köln Hbf 05:30, Siegburg/Bonn 05:58/06:00 (+2 min, platform 2 instead of 1), and the
 * stop Köln/Bonn Flughafen is cancelled.
 */
final class DbFixtures
{
  static final ZoneId BERLIN = ZoneId.of("Europe/Berlin");
  static final String TRIP_ID = "20261126_03:47_de-DELFI_3490175978";

  private DbFixtures() {}

  /** Local time "hh:mm" on 2026-11-26. */
  @NonNull
  static Instant at(@NonNull String hhmm)
  {
    return LocalDateTime.parse("2026-11-26T" + hhmm).atZone(BERLIN).toInstant();
  }

  @NonNull
  static DbData.Station station(@NonNull String name, @NonNull String eva, double lat, double lon)
  {
    return new DbData.Station(eva, name, lat, lon);
  }

  static final DbData.Station KOELN = station("Köln Hbf", "8000207", 50.94282, 6.959197);
  static final DbData.Station AIRPORT = station("Köln/Bonn Flughafen", "8003330", 50.878968, 7.122224);
  static final DbData.Station SIEGBURG = station("Siegburg/Bonn", "8005556", 50.794052, 7.202616);
  static final DbData.Station FRA_AIRPORT = station("Frankfurt(M) Flughafen Fernbf", "8070003", 50.052925, 8.569776);

  @NonNull
  static DbData.Stop stop(@NonNull DbData.Station s, @Nullable String pa, @Nullable String a, @Nullable String pd,
                          @Nullable String d, @Nullable String platform, @Nullable String changed, boolean cancelled)
  {
    return new DbData.Stop(s, pa != null ? at(pa) : null, a != null ? at(a) : null, pd != null ? at(pd) : null,
                           d != null ? at(d) : null, platform, changed, cancelled, false);
  }

  /** DB's run of ICE 523 (searched at the given stop index). */
  @NonNull
  static DbData.Trip trip523(int stationStop)
  {
    return trip523(stationStop, "05:58", "06:00");
  }

  /** DB's run with the given planned and expected arrival at Siegburg/Bonn. */
  @NonNull
  static DbData.Trip trip523(int stationStop, @NonNull String plannedArrSiegburg, @NonNull String arrSiegburg)
  {
    return new DbData.Trip(
        "2|#VN#1#DA#261126#ZE#523#", "ICE 523", "523", "DB Fernverkehr AG", "2026-11-26", false,
        Collections.singletonList("Bauarbeiten: geänderte Fahrzeiten"),
        Arrays.asList(stop(KOELN, "05:12", "05:14", "05:30", "05:32", "5", null, false),
                      stop(AIRPORT, "05:45", null, "05:46", null, "Fern 1", null, true),
                      stop(SIEGBURG, plannedArrSiegburg, arrSiegburg, "06:00", "06:02", "1", "2", false),
                      stop(FRA_AIRPORT, "06:41", "06:43", "06:43", "06:45", "Fern 4", null, false)),
        stationStop);
  }

  @NonNull
  static TransitPlace feedPlace(@NonNull DbData.Station s, @Nullable String arr, @Nullable String dep,
                                @Nullable String track)
  {
    // DELFI platforms are some 50 m off DB's station point.
    return place(s.name)
        .stop("de:" + s.eva)
        .at(s.lat + 0.0004, s.lon - 0.0003)
        .arrival(arr != null ? at(arr) : null, arr != null ? at(arr) : null)
        .departure(dep != null ? at(dep) : null, dep != null ? at(dep) : null)
        .track(track, track)
        .build();
  }

  /** The ride as in Transitous: Köln Hbf 05:15 -> Siegburg/Bonn 05:43/05:45 via the airport, no realtime. */
  @NonNull
  static TransitLeg feedRide()
  {
    return leg(TransitMode.HIGHSPEED_RAIL)
        .from(feedPlace(KOELN, null, "05:15", "5"))
        .to(feedPlace(SIEGBURG, "05:43", null, "1"))
        .stops(feedPlace(AIRPORT, "05:30", "05:31", null))
        .times(at("05:15"), at("05:43"))
        .line("ICE 523", "FFFFFF", "000000")
        .direction("Nürnberg Hbf")
        .train("DB Fernverkehr AG", "523", TRIP_ID)
        .build();
  }

  @NonNull
  static List<DbData.Departure> board(@NonNull DbData.Departure... departures)
  {
    return new ArrayList<>(Arrays.asList(departures));
  }

  @NonNull
  static DbData.Departure dbDeparture(@NonNull String number, @NonNull String date, @NonNull Instant planned,
                                      @Nullable Instant time, @Nullable String platform, @Nullable String changed,
                                      boolean cancelled)
  {
    return new DbData.Departure("2|#VN#1#ZE#" + number + "#", "X " + number, "X", number, date, SIEGBURG, planned, time,
                                platform, changed, cancelled, Collections.emptyList());
  }
}
