package app.organicmaps.transit;

import androidx.annotation.NonNull;

/** Localized text fragments for {@link TransitFormatter}; implemented with Android resources in the app. */
public interface TransitTexts
{
  /** E.g. "12 min". */
  @NonNull
  String minutes(long minutes);

  /** E.g. "1 h 5 min"; minutes may be 0 ("2 h"). */
  @NonNull
  String hoursMinutes(long hours, long minutes);

  /** E.g. "Direct", "1 transfer", "2 transfers". */
  @NonNull
  String transfers(int transfers);

  /** E.g. "Depart now". */
  @NonNull
  String departNow();

  /** E.g. "Depart 14:05". */
  @NonNull
  String departAt(@NonNull String time);

  /** E.g. "Arrive by 14:05". */
  @NonNull
  String arriveBy(@NonNull String time);

  /** Platform of a train, e.g. "Pl. 3". */
  @NonNull
  String track(@NonNull String track);

  /** Where a bus or tram stops, e.g. "Stop A1" (German "Steig", not "Gleis"). */
  @NonNull
  String busStop(@NonNull String track);

  /** Delay in words for screen readers, e.g. "3 minutes late". */
  @NonNull
  String late(long minutes);

  @NonNull
  String early(long minutes);

  @NonNull
  String onTime();

  /** E.g. "Walk 5 min (350 m)"; distance may be empty. */
  @NonNull
  String walk(@NonNull String duration, @NonNull String distance);

  /** E.g. "350 m" or "1.2 km". */
  @NonNull
  String distance(double meters);

  /** Name of the start point of a query (MOTIS calls it "START"). */
  @NonNull
  String start();

  /** Name of the destination of a query (MOTIS calls it "END"). */
  @NonNull
  String destination();

  /** E.g. "2 stops"; used for collapsed intermediate stops. */
  @NonNull
  String stops(int count);

  /** E.g. "Searching connections…". */
  @NonNull
  String searching();

  /** E.g. "No connections found." */
  @NonNull
  String noConnections();

  /** E.g. "5 connections". */
  @NonNull
  String connections(int count);

  /** E.g. "My position", for a search from or to the own position. */
  @NonNull
  String myPosition();

  /** E.g. "in 25 min" for a departure. */
  @NonNull
  String inTime(@NonNull String duration);

  /** E.g. "now" for a departure within the current minute. */
  @NonNull
  String departingNow();

  /** E.g. "on the way", for a connection that has departed and not arrived yet. */
  @NonNull
  String onTheWay();

  /**
   * Direction of a departure that realtime data cuts short, e.g. "Bertha-von-Suttner-Platz (instead of Siegburg)".
   */
  @NonNull
  String shortenedDirection(@NonNull String direction, @NonNull String scheduledDirection);

  /** Short label of data from DB's own (unofficial) interfaces, e.g. "DB". */
  @NonNull
  String dbSource();

  /** E.g. "Timetable changed: 06:00 instead of 05:45" (DB moved the train at short notice). */
  @NonNull
  String timetableChanged(@NonNull String time, @NonNull String feedTime);

  /** E.g. "Connection at risk according to DB". */
  @NonNull
  String transferAtRisk();

  /** E.g. "Connection missed according to DB". */
  @NonNull
  String transferMissed();

  /** E.g. "Times according to DB", for a connection that DB data changed. */
  @NonNull
  String accordingToDb();
}
