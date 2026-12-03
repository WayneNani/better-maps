package app.organicmaps.sdk.transit.db;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.sdk.transit.TransitDeparture;
import app.organicmaps.sdk.transit.TransitDepartures;
import app.organicmaps.sdk.transit.TransitItineraries;
import app.organicmaps.sdk.transit.TransitItinerary;
import app.organicmaps.sdk.transit.TransitLeg;
import app.organicmaps.sdk.transit.TransitOverlays;
import app.organicmaps.sdk.transit.TransitPlace;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Lays DB data over the feed's (Transitous) departures and rides: matching by train number, start day and time,
 * stops by coordinates and name. Pure functions; the models are immutable, changed objects are copies marked with
 * {@link #SOURCE}. Objects without changes are returned as they are.
 */
public final class DbOverlay
{
  /** Marks data that DB changed ({@link TransitLeg#getRealtimeSource()}). */
  public static final String SOURCE = "DB";

  /** How far DB's planned time may be from the feed's (short-notice timetable changes). */
  static final long MAX_TIME_DIFFERENCE_SECONDS = 90 * 60;
  /** How far a DB station may be from the feed's stop (platforms of large stations are far apart). */
  static final double MAX_STOP_DISTANCE_METERS = 1500;
  /** Less time to change than this, and less than planned, is "at risk". */
  static final long AT_RISK_SECONDS = 3 * 60;
  /** Messages of DB shown with a changed ride, at most. */
  static final int MAX_REMARKS = 3;

  private DbOverlay() {}

  /** Whether a departure may get DB data: a DB train with a number and a scheduled time. */
  public static boolean isCandidate(@NonNull TransitDeparture departure)
  {
    return DbTrain.isDbRail(departure.getAgencyName(), departure.getMode()) && DbTrain.of(departure).getNumber() != null
 && departure.getScheduledDeparture() != null;
  }

  /** Whether a leg may get DB data: a ride with a DB train that has a number. */
  public static boolean isCandidate(@NonNull TransitLeg leg)
  {
    return leg.isTransit() && DbTrain.isDbRail(leg.getAgencyName(), leg.getMode()) && DbTrain.of(leg).getNumber() != null;
  }

  /** The DB departure of the same train: same number, start day at most a day apart, closest planned time. */
  @Nullable
  static DbData.Departure match(@NonNull TransitDeparture departure, @NonNull List<DbData.Departure> board)
  {
    final String number = DbTrain.of(departure).getNumber();
    final Instant scheduled = departure.getScheduledDeparture();
    if (number == null || scheduled == null)
      return null;
    final String date = DbTrain.serviceDate(departure.getTripId());
    DbData.Departure best = null;
    long bestDiff = Long.MAX_VALUE;
    for (DbData.Departure d : board)
    {
      if (!number.equals(d.number) || !DbTrain.datesClose(date, d.date))
        continue;
      final long diff = Math.abs(Duration.between(scheduled, d.plannedTime).getSeconds());
      if (diff <= MAX_TIME_DIFFERENCE_SECONDS && diff < bestDiff)
      {
        best = d;
        bestDiff = diff;
      }
    }
    return best;
  }

  /** The departures with DB data where the trains match, sorted by expected time again. */
  @NonNull
  public static TransitDepartures apply(@NonNull TransitDepartures departures, @NonNull DbData.Departures board)
  {
    final List<TransitDeparture> result = new ArrayList<>(departures.getDepartures().size());
    boolean changed = false;
    for (TransitDeparture d : departures.getDepartures())
    {
      TransitDeparture out = d;
      final DbData.Departure db = isCandidate(d) ? match(d, board.departures) : null;
      if (db != null)
      {
        final TransitPlace place = d.getPlace();
        final String[] tracks = tracks(place, db.plannedPlatform, db.platform);
        out = TransitOverlays.departure(
            d, new TransitOverlays.StopUpdate(null, null, db.plannedTime, db.time, tracks[0], tracks[1], db.cancelled),
            false, SOURCE);
      }
      changed |= out != d;
      result.add(out);
    }
    if (!changed)
      return departures;
    final List<TransitDeparture> sorted = new ArrayList<>(result);
    Collections.sort(sorted, Comparator.comparing(DbOverlay::expected));
    return TransitOverlays.departures(departures, sorted);
  }

  @NonNull
  private static Instant expected(@NonNull TransitDeparture d)
  {
    final Instant t = d.getDeparture() != null ? d.getDeparture() : d.getScheduledDeparture();
    return t != null ? t : Instant.EPOCH;
  }

  /** The ride with the times, tracks and cancellations of the DB run at its stops. */
  @NonNull
  public static TransitLeg apply(@NonNull TransitLeg leg, @NonNull DbData.Trip trip)
  {
    final List<DbData.Stop> stops = trip.stops;
    int from = -1;
    if (trip.stationStop >= 0 && fits(leg.getFrom(), stops.get(trip.stationStop), true))
      from = trip.stationStop;
    if (from < 0)
      from = matchStop(leg.getFrom(), stops, 0, stops.size(), true);
    if (from < 0)
      return leg;
    final int to = matchStop(leg.getTo(), stops, from + 1, stops.size(), false);

    final List<TransitOverlays.StopUpdate> intermediates = new ArrayList<>();
    final List<TransitPlace> places = leg.getIntermediateStops();
    if (to > from + 1 && !places.isEmpty())
    {
      int next = from + 1;
      for (TransitPlace place : places)
      {
        final int i = matchStop(place, stops, next, to, place.getScheduledDeparture() != null);
        if (i >= 0)
        {
          intermediates.add(update(place, stops.get(i)));
          next = i + 1;
        }
        else
          intermediates.add(null);
      }
    }
    final TransitOverlays.StopUpdate fromUpdate = update(leg.getFrom(), stops.get(from));
    final TransitOverlays.StopUpdate toUpdate = to >= 0 ? update(leg.getTo(), stops.get(to)) : null;
    final TransitLeg changed =
        TransitOverlays.leg(leg, fromUpdate, toUpdate, intermediates, trip.cancelled, Collections.emptyList(), SOURCE);
    if (changed == leg || trip.remarks.isEmpty())
      return changed;
    return TransitOverlays.leg(leg, fromUpdate, toUpdate, intermediates, trip.cancelled,
                               trip.remarks.subList(0, Math.min(MAX_REMARKS, trip.remarks.size())), SOURCE);
  }

  /**
   * The itinerary with DB data for some rides (key: leg index). Walks move with the rides (before the first ride they
   * end at its new departure, afterwards they start at the arrival before), and each change gets a transfer risk if
   * it does not work as planned any more.
   */
  @NonNull
  public static TransitItinerary apply(@NonNull TransitItinerary itinerary, @NonNull Map<Integer, DbData.Trip> trips)
  {
    final List<TransitLeg> original = itinerary.getLegs();
    final List<TransitLeg> legs = new ArrayList<>(original);
    final Set<Integer> changed = new HashSet<>();
    for (Map.Entry<Integer, DbData.Trip> e : trips.entrySet())
    {
      final int i = e.getKey();
      if (i < 0 || i >= legs.size() || !legs.get(i).isTransit())
        continue;
      final TransitLeg leg = apply(legs.get(i), e.getValue());
      if (leg != legs.get(i))
      {
        legs.set(i, leg);
        changed.add(i);
      }
    }
    if (changed.isEmpty())
      return itinerary;

    int first = -1;
    for (int i = 0; i < legs.size() && first < 0; ++i)
      if (legs.get(i).isTransit())
        first = i;
    // Street legs before the first ride move with its departure.
    for (int i = first - 1; i >= 0; --i)
    {
      final Duration shift = Duration.between(original.get(i + 1).getStartTime(), legs.get(i + 1).getStartTime());
      if (!shift.isZero())
        legs.set(i, TransitItineraries.startingAt(legs.get(i), legs.get(i).getStartTime().plus(shift)));
    }
    // Street legs after a ride move with the arrival before them.
    for (int i = Math.max(first, 0) + 1; i < legs.size(); ++i)
    {
      if (legs.get(i).isTransit())
        continue;
      final Duration shift = Duration.between(original.get(i - 1).getEndTime(), legs.get(i - 1).getEndTime());
      if (!shift.isZero())
        legs.set(i, TransitItineraries.startingAt(legs.get(i), legs.get(i).getStartTime().plus(shift)));
    }

    int previous = -1;
    for (int i = 0; i < legs.size(); ++i)
    {
      if (!legs.get(i).isTransit())
        continue;
      if (previous >= 0 && !legs.get(i).isInterlineWithPreviousLeg()
          && (changed.contains(i) || changed.contains(previous)))
      {
        final long buffer = buffer(legs, previous, i);
        final long planned = buffer(original, previous, i);
        TransitLeg.TransferRisk risk = TransitLeg.TransferRisk.NONE;
        if (buffer < 0)
          risk = TransitLeg.TransferRisk.MISSED;
        else if (buffer < AT_RISK_SECONDS && buffer < planned)
          risk = TransitLeg.TransferRisk.AT_RISK;
        legs.set(i, TransitOverlays.withTransferRisk(legs.get(i), risk, SOURCE));
      }
      previous = i;
    }
    return TransitOverlays.itinerary(itinerary, legs);
  }

  /** Seconds between arriving with ride {@code from} (plus the street legs between) and ride {@code to} leaving. */
  private static long buffer(@NonNull List<TransitLeg> legs, int from, int to)
  {
    long walk = 0;
    for (int i = from + 1; i < to; ++i)
      walk += Math.max(0, Duration.between(legs.get(i).getStartTime(), legs.get(i).getEndTime()).getSeconds());
    return Duration.between(legs.get(from).getEndTime(), legs.get(to).getStartTime()).getSeconds() - walk;
  }

  /** The update of a feed stop from a DB stop; a DB track like "2 A-C" for the feed's "2" keeps the feed's. */
  @NonNull
  static TransitOverlays.StopUpdate update(@NonNull TransitPlace place, @NonNull DbData.Stop stop)
  {
    final String[] tracks = tracks(place, stop.plannedPlatform, stop.platform);
    return new TransitOverlays.StopUpdate(stop.plannedArrival, stop.arrival, stop.plannedDeparture, stop.departure,
                                          tracks[0], tracks[1], stop.cancelled);
  }

  /** {scheduled, expected} track: DB's, unless DB's planned one only adds sectors to the feed's. */
  @NonNull
  private static String[] tracks(@NonNull TransitPlace place, @Nullable String planned, @Nullable String changed)
  {
    final String feed = place.getScheduledTrack();
    if (planned != null && feed != null && firstToken(planned).equalsIgnoreCase(firstToken(feed)))
    {
      if (changed == null)
        return new String[] {feed, place.getTrack()};
      return new String[] {feed, changed};
    }
    return new String[] {planned, changed};
  }

  @NonNull
  private static String firstToken(@NonNull String s)
  {
    final String t = s.trim();
    final int space = t.indexOf(' ');
    return space < 0 ? t : t.substring(0, space);
  }

  /**
   * Index of the DB stop in [lo, hi) that is the feed's place: near enough (or the same name without coordinates)
   * and with a planned time close to the feed's; the nearest wins. -1 if none.
   */
  static int matchStop(@NonNull TransitPlace place, @NonNull List<DbData.Stop> stops, int lo, int hi, boolean departure)
  {
    int best = -1;
    double bestScore = Double.MAX_VALUE;
    for (int i = Math.max(0, lo); i < Math.min(hi, stops.size()); ++i)
    {
      final DbData.Stop stop = stops.get(i);
      if (!fits(place, stop, departure))
        continue;
      final double distance = distance(place, stop.station);
      final Instant feed = feedTime(place, departure);
      final Instant db = departure ? stop.plannedDeparture : stop.plannedArrival;
      final double minutes = feed != null && db != null ? Math.abs(Duration.between(feed, db).getSeconds()) / 60.0 : 0;
      final double score = (Double.isNaN(distance) ? 500 : distance) / 100 + minutes
                         + (1 - nameSimilarity(place.getName(), stop.station.name)) * 5;
      if (score < bestScore)
      {
        best = i;
        bestScore = score;
      }
    }
    return best;
  }

  private static boolean fits(@NonNull TransitPlace place, @NonNull DbData.Stop stop, boolean departure)
  {
    final double distance = distance(place, stop.station);
    if (Double.isNaN(distance))
    {
      if (nameSimilarity(place.getName(), stop.station.name) < 0.5)
        return false;
    }
    else if (distance > MAX_STOP_DISTANCE_METERS)
      return false;
    final Instant feed = feedTime(place, departure);
    Instant db = departure ? stop.plannedDeparture : stop.plannedArrival;
    if (db == null)
      db = departure ? stop.plannedArrival : stop.plannedDeparture;
    return feed == null || db == null || Math.abs(Duration.between(feed, db).getSeconds()) <= MAX_TIME_DIFFERENCE_SECONDS;
  }

  @Nullable
  private static Instant feedTime(@NonNull TransitPlace place, boolean departure)
  {
    final Instant primary = departure ? place.getScheduledDeparture() : place.getScheduledArrival();
    if (primary != null)
      return primary;
    return departure ? place.getScheduledArrival() : place.getScheduledDeparture();
  }

  /** Meters between the place and the station, NaN if a coordinate is missing. */
  static double distance(@NonNull TransitPlace place, @NonNull DbData.Station station)
  {
    if (Double.isNaN(place.getLat()) || Double.isNaN(place.getLon()) || (place.getLat() == 0 && place.getLon() == 0)
        || !station.hasCoordinates())
      return Double.NaN;
    final double r = 6371000;
    final double p1 = Math.toRadians(place.getLat());
    final double p2 = Math.toRadians(station.lat);
    final double dp = p2 - p1;
    final double dl = Math.toRadians(station.lon - place.getLon());
    final double a = Math.sin(dp / 2) * Math.sin(dp / 2) + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
    return 2 * r * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
  }

  /** 1 for equal station names (after normalizing "Hauptbahnhof"/"Hbf", umlauts, punctuation), else token overlap. */
  static double nameSimilarity(@Nullable String a, @Nullable String b)
  {
    final List<String> ta = tokens(a);
    final List<String> tb = tokens(b);
    if (ta.isEmpty() || tb.isEmpty())
      return 0;
    final String ja = String.join("", ta);
    final String jb = String.join("", tb);
    if (ja.equals(jb))
      return 1;
    if (ja.contains(jb) || jb.contains(ja))
      return 0.8;
    final Set<String> sa = new HashSet<>(ta);
    final Set<String> union = new HashSet<>(ta);
    union.addAll(tb);
    int common = 0;
    for (String t : new HashSet<>(tb))
      if (sa.contains(t))
        ++common;
    return (double) common / union.size();
  }

  @NonNull
  private static List<String> tokens(@Nullable String s)
  {
    final List<String> out = new ArrayList<>();
    if (s == null)
      return out;
    final String n = s.toLowerCase(Locale.ROOT)
                         .replace("ä", "ae")
                         .replace("ö", "oe")
                         .replace("ü", "ue")
                         .replace("ß", "ss")
                         .replaceAll("[^\\p{L}\\p{N}]+", " ")
                         .trim();
    if (n.isEmpty())
      return out;
    for (String t : n.split(" "))
    {
      switch (t)
      {
      case "hauptbahnhof": t = "hbf"; break;
      case "bahnhof":
      case "bhf": t = "bf"; break;
      }
      out.add(t);
    }
    return out;
  }
}
