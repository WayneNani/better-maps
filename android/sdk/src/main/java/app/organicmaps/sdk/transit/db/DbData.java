package app.organicmaps.sdk.transit.db;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Answers of the DB overlay server (services/db-overlay), read from JSON without reflection (nothing for R8 to
 * strip). Times are instants; "planned" is DB's current timetable, the others are prognoses (null without realtime).
 */
public final class DbData
{
  private DbData() {}

  public static final class Station
  {
    @NonNull
    public final String eva;
    @NonNull
    public final String name;
    public final double lat;
    public final double lon;

    public Station(@NonNull String eva, @NonNull String name, double lat, double lon)
    {
      this.eva = eva;
      this.name = name;
      this.lat = lat;
      this.lon = lon;
    }

    public boolean hasCoordinates()
    {
      return !Double.isNaN(lat) && !Double.isNaN(lon) && (lat != 0 || lon != 0);
    }
  }

  public static final class Departure
  {
    @NonNull
    public final String tripId;
    @NonNull
    public final String line;
    @Nullable
    public final String category;
    @Nullable
    public final String number;
    @Nullable
    public final String date;
    @NonNull
    public final Station stop;
    @NonNull
    public final Instant plannedTime;
    @Nullable
    public final Instant time;
    @Nullable
    public final String plannedPlatform;
    @Nullable
    public final String platform;
    public final boolean cancelled;
    @NonNull
    public final List<String> remarks;

    public Departure(@NonNull String tripId, @NonNull String line, @Nullable String category, @Nullable String number,
                     @Nullable String date, @NonNull Station stop, @NonNull Instant plannedTime, @Nullable Instant time,
                     @Nullable String plannedPlatform, @Nullable String platform, boolean cancelled,
                     @NonNull List<String> remarks)
    {
      this.tripId = tripId;
      this.line = line;
      this.category = category;
      this.number = number;
      this.date = date;
      this.stop = stop;
      this.plannedTime = plannedTime;
      this.time = time;
      this.plannedPlatform = plannedPlatform;
      this.platform = platform;
      this.cancelled = cancelled;
      this.remarks = remarks;
    }
  }

  public static final class Departures
  {
    @NonNull
    public final Station station;
    @NonNull
    public final List<Departure> departures;

    public Departures(@NonNull Station station, @NonNull List<Departure> departures)
    {
      this.station = station;
      this.departures = departures;
    }
  }

  public static final class Stop
  {
    @NonNull
    public final Station station;
    @Nullable
    public final Instant plannedArrival;
    @Nullable
    public final Instant arrival;
    @Nullable
    public final Instant plannedDeparture;
    @Nullable
    public final Instant departure;
    @Nullable
    public final String plannedPlatform;
    @Nullable
    public final String platform;
    public final boolean cancelled;
    public final boolean additional;

    public Stop(@NonNull Station station, @Nullable Instant plannedArrival, @Nullable Instant arrival,
                @Nullable Instant plannedDeparture, @Nullable Instant departure, @Nullable String plannedPlatform,
                @Nullable String platform, boolean cancelled, boolean additional)
    {
      this.station = station;
      this.plannedArrival = plannedArrival;
      this.arrival = arrival;
      this.plannedDeparture = plannedDeparture;
      this.departure = departure;
      this.plannedPlatform = plannedPlatform;
      this.platform = platform;
      this.cancelled = cancelled;
      this.additional = additional;
    }
  }

  public static final class Trip
  {
    @NonNull
    public final String id;
    @NonNull
    public final String line;
    @Nullable
    public final String number;
    @Nullable
    public final String operator;
    @Nullable
    public final String date;
    public final boolean cancelled;
    @NonNull
    public final List<String> remarks;
    @NonNull
    public final List<Stop> stops;
    /** Index of the station the train was searched at, -1 if unknown. */
    public final int stationStop;

    public Trip(@NonNull String id, @NonNull String line, @Nullable String number, @Nullable String operator,
                @Nullable String date, boolean cancelled, @NonNull List<String> remarks, @NonNull List<Stop> stops,
                int stationStop)
    {
      this.id = id;
      this.line = line;
      this.number = number;
      this.operator = operator;
      this.date = date;
      this.cancelled = cancelled;
      this.remarks = remarks;
      this.stops = stops;
      this.stationStop = stationStop;
    }
  }

  /** @throws JsonParseException if a required value is missing or invalid. */
  @NonNull
  public static Departures departuresFromJson(@NonNull JsonObject json)
  {
    final Station station = station(object(json.get("station"), "station"));
    final List<Departure> departures = new ArrayList<>();
    for (JsonElement e : array(json, "departures"))
    {
      final JsonObject d = object(e, "departure");
      departures.add(new Departure(string(d, "tripId", ""), string(d, "line", ""), string(d, "category", null),
                                   DbTrain.normalizeNumber(string(d, "number", null)), string(d, "date", null),
                                   d.has("stop") ? station(object(d.get("stop"), "stop")) : station,
                                   requiredInstant(d, "plannedTime"), instant(d, "time"),
                                   string(d, "plannedPlatform", null), string(d, "platform", null),
                                   bool(d, "cancelled"), strings(d, "remarks")));
    }
    return new Departures(station, Collections.unmodifiableList(departures));
  }

  /** @throws JsonParseException if a required value is missing or invalid. */
  @NonNull
  public static Trip tripFromJson(@NonNull JsonObject json)
  {
    final JsonObject t = object(json.get("trip"), "trip");
    final List<Stop> stops = new ArrayList<>();
    for (JsonElement e : array(t, "stops"))
    {
      final JsonObject s = object(e, "stop");
      stops.add(new Stop(station(object(s.get("station"), "station")), instant(s, "plannedArrival"),
                         instant(s, "arrival"), instant(s, "plannedDeparture"), instant(s, "departure"),
                         string(s, "plannedPlatform", null), string(s, "platform", null), bool(s, "cancelled"),
                         bool(s, "additional")));
    }
    final JsonElement idx = json.get("stationStop");
    final int stationStop =
        idx != null && idx.isJsonPrimitive() && idx.getAsJsonPrimitive().isNumber() ? idx.getAsInt() : -1;
    return new Trip(string(t, "id", ""), string(t, "line", ""), DbTrain.normalizeNumber(string(t, "number", null)),
                    string(t, "operator", null), string(t, "date", null), bool(t, "cancelled"), strings(t, "remarks"),
                    Collections.unmodifiableList(stops), stationStop < stops.size() ? stationStop : -1);
  }

  @NonNull
  private static Station station(@NonNull JsonObject json)
  {
    final String eva = string(json, "eva", null);
    if (eva == null)
      throw new JsonParseException("Missing eva");
    return new Station(eva, string(json, "name", ""), number(json, "lat"), number(json, "lon"));
  }

  @NonNull
  private static JsonObject object(@Nullable JsonElement element, @NonNull String what)
  {
    if (element == null || !element.isJsonObject())
      throw new JsonParseException("Missing or invalid " + what);
    return element.getAsJsonObject();
  }

  @NonNull
  private static JsonArray array(@NonNull JsonObject json, @NonNull String key)
  {
    final JsonElement element = json.get(key);
    return element != null && element.isJsonArray() ? element.getAsJsonArray() : new JsonArray();
  }

  @Nullable
  private static String string(@NonNull JsonObject json, @NonNull String key, @Nullable String fallback)
  {
    final JsonElement element = json.get(key);
    if (element == null || !element.isJsonPrimitive())
      return fallback;
    final String s = element.getAsString();
    return s.isEmpty() ? fallback : s;
  }

  @NonNull
  private static List<String> strings(@NonNull JsonObject json, @NonNull String key)
  {
    final List<String> out = new ArrayList<>();
    for (JsonElement e : array(json, key))
      if (e.isJsonPrimitive() && !e.getAsString().trim().isEmpty())
        out.add(e.getAsString().trim());
    return Collections.unmodifiableList(out);
  }

  private static boolean bool(@NonNull JsonObject json, @NonNull String key)
  {
    final JsonElement element = json.get(key);
    return element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isBoolean()
 && element.getAsBoolean();
  }

  private static double number(@NonNull JsonObject json, @NonNull String key)
  {
    final JsonElement element = json.get(key);
    if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber())
      return Double.NaN;
    return element.getAsDouble();
  }

  @Nullable
  private static Instant instant(@NonNull JsonObject json, @NonNull String key)
  {
    final String value = string(json, key, null);
    if (value == null)
      return null;
    try
    {
      return OffsetDateTime.parse(value).toInstant();
    }
    catch (DateTimeException e)
    {
      throw new JsonParseException("Invalid time " + key, e);
    }
  }

  @NonNull
  private static Instant requiredInstant(@NonNull JsonObject json, @NonNull String key)
  {
    final Instant value = instant(json, key);
    if (value == null)
      throw new JsonParseException("Missing time " + key);
    return value;
  }
}
