package app.organicmaps.sdk.transit.db;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.sdk.transit.TransitDeparture;
import app.organicmaps.sdk.transit.TransitLeg;
import app.organicmaps.sdk.transit.TransitMode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A train as named in timetables: category, line and train number. "ICE 523" is category ICE with number 523;
 * "RE 5 (10512)" is line RE 5 with number 10512; for "S 12" or "RB 82" the number after the category is the line, the
 * train number is unknown.
 */
public final class DbTrain
{
  /** Categories whose name is followed by the train number. */
  private static final Set<String> NUMBERED = new HashSet<>(
      Arrays.asList("ICE", "IC", "EC", "ECE", "IR", "D", "EN", "NJ", "RJ", "RJX", "TGV", "FLX", "WB", "ES", "EST"));

  private static final Pattern PAREN = Pattern.compile("\\((\\d{1,6})\\)");
  private static final Pattern NAME = Pattern.compile("^([A-Za-zÄÖÜäöü]+)\\s*(\\d{1,6})$");

  @Nullable
  private final String mCategory;
  @Nullable
  private final String mNumber;

  private DbTrain(@Nullable String category, @Nullable String number)
  {
    mCategory = category;
    mNumber = number;
  }

  /** E.g. "ICE", "RE", "S"; null if unknown. */
  @Nullable
  public String getCategory()
  {
    return mCategory;
  }

  /** The train number without leading zeros, e.g. "523"; null if unknown. */
  @Nullable
  public String getNumber()
  {
    return mNumber;
  }

  @NonNull
  public static DbTrain parse(@Nullable String name)
  {
    if (name == null)
      return new DbTrain(null, null);
    final String s = name.trim().replaceAll("\\s+", " ");
    final Matcher paren = PAREN.matcher(s);
    if (paren.find())
      return new DbTrain(firstWord(PAREN.matcher(s).replaceAll("").trim()), normalizeNumber(paren.group(1)));
    final String number = normalizeNumber(s);
    if (number != null)
      return new DbTrain(null, number);
    final Matcher m = NAME.matcher(s);
    if (m.matches())
    {
      final String category = m.group(1).toUpperCase(Locale.ROOT);
      return new DbTrain(category, NUMBERED.contains(category) ? normalizeNumber(m.group(2)) : null);
    }
    return new DbTrain(firstWord(s), null);
  }

  /**
   * The train of a ride: the trip short name is the train number in DELFI ("523", "03128"); otherwise the display
   * name ("ICE 523").
   */
  @NonNull
  public static DbTrain of(@NonNull TransitLeg leg)
  {
    return of(leg.getTripShortName(), leg.getDisplayName(), leg.getRouteShortName());
  }

  @NonNull
  public static DbTrain of(@NonNull TransitDeparture departure)
  {
    return of(departure.getTripShortName(), departure.getDisplayName(), departure.getRouteShortName());
  }

  @NonNull
  static DbTrain of(@Nullable String tripShortName, @Nullable String displayName, @Nullable String routeShortName)
  {
    final DbTrain line = parse(displayName != null ? displayName : routeShortName);
    final DbTrain trip = parse(tripShortName);
    if (trip.mNumber != null)
      return new DbTrain(trip.mCategory != null ? trip.mCategory : line.mCategory, trip.mNumber);
    if (trip.mCategory != null && line.mNumber == null)
      return new DbTrain(trip.mCategory, null);
    return line;
  }

  /** Digits without leading zeros ("03128" -> "3128"), null if s is not a number of at most six digits. */
  @Nullable
  public static String normalizeNumber(@Nullable String s)
  {
    if (s == null)
      return null;
    final String t = s.trim();
    if (t.isEmpty() || t.length() > 6)
      return null;
    for (int i = 0; i < t.length(); ++i)
      if (t.charAt(i) < '0' || t.charAt(i) > '9')
        return null;
    int start = 0;
    while (start < t.length() - 1 && t.charAt(start) == '0')
      ++start;
    return t.substring(start);
  }

  /**
   * The service day of a MOTIS trip id ("20261126_03:47_de-DELFI_3490175978" -> 2026-11-26), i.e. the day the trip
   * starts according to its timetable; null if the id has another form.
   */
  @Nullable
  public static String serviceDate(@Nullable String tripId)
  {
    if (tripId == null || tripId.length() < 9 || tripId.charAt(8) != '_')
      return null;
    final String d = tripId.substring(0, 8);
    try
    {
      return LocalDate.of(Integer.parseInt(d.substring(0, 4)), Integer.parseInt(d.substring(4, 6)),
                          Integer.parseInt(d.substring(6, 8)))
          .toString();
    }
    catch (RuntimeException e)
    {
      return null;
    }
  }

  /** True if two days (yyyy-mm-dd) are at most one day apart (trains over midnight); unknown days match. */
  public static boolean datesClose(@Nullable String a, @Nullable String b)
  {
    if (a == null || b == null)
      return true;
    try
    {
      final long days = Math.abs(LocalDate.parse(a).toEpochDay() - LocalDate.parse(b).toEpochDay());
      return days <= 1;
    }
    catch (DateTimeParseException e)
    {
      return true;
    }
  }

  /**
   * Whether the overlay applies: rail (long-distance, regional, S-Bahn) of a DB company ("DB Fernverkehr AG",
   * "DB Regio AG NRW", "DB RegioNetz …", S-Bahn Berlin and Hamburg, which belong to DB).
   */
  public static boolean isDbRail(@Nullable String agencyName, @NonNull TransitMode mode)
  {
    switch (mode)
    {
    case RAIL:
    case HIGHSPEED_RAIL:
    case LONG_DISTANCE:
    case NIGHT_RAIL:
    case REGIONAL_FAST_RAIL:
    case REGIONAL_RAIL:
    case SUBURBAN: break;
    default: return false;
    }
    return isDbAgency(agencyName);
  }

  public static boolean isDbAgency(@Nullable String agencyName)
  {
    if (agencyName == null)
      return false;
    final String a = agencyName.trim().toLowerCase(Locale.ROOT);
    return a.equals("db") || a.startsWith("db ") || a.startsWith("db-") || a.startsWith("deutsche bahn")
 || a.startsWith("s-bahn berlin") || a.startsWith("s-bahn hamburg");
  }

  @Nullable
  private static String firstWord(@NonNull String s)
  {
    final String[] words = s.trim().split(" ");
    if (words.length == 0 || words[0].isEmpty())
      return null;
    String w = words[0].toUpperCase(Locale.ROOT);
    int end = w.length();
    while (end > 0 && Character.isDigit(w.charAt(end - 1)))
      --end;
    w = w.substring(0, end);
    return w.isEmpty() ? null : w;
  }

  @NonNull
  @Override
  public String toString()
  {
    return (mCategory != null ? mCategory : "?") + " " + (mNumber != null ? mNumber : "?");
  }
}
