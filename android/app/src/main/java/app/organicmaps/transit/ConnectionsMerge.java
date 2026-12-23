package app.organicmaps.transit;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.sdk.transit.TransitItinerary;
import app.organicmaps.sdk.transit.TransitLeg;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BinaryOperator;
import java.util.function.Predicate;

/**
 * Puts a fresh answer for a running search into the list that is shown, so that the list stays as it is apart from the
 * new data: a connection is recognized by its rides, independent of delays, and keeps its place.
 */
public final class ConnectionsMerge
{
  /** The merged connections in time order. */
  @NonNull
  final List<TransitItinerary> mItineraries;
  /** Connections of earlier (later) pages are still there: the paging goes on from them, not from the fresh page. */
  final boolean mKeepsEarlier;
  final boolean mKeepsLater;

  private ConnectionsMerge(@NonNull List<TransitItinerary> itineraries, boolean keepsEarlier, boolean keepsLater)
  {
    mItineraries = itineraries;
    mKeepsEarlier = keepsEarlier;
    mKeepsLater = keepsLater;
  }

  /**
   * Identity of a connection by its rides (trip and stops), the same with other delays. Trip ids contain the day;
   * without one, line and scheduled departure stand in (DB data may change the latter).
   */
  @NonNull
  static String key(@NonNull TransitItinerary itinerary)
  {
    final StringBuilder sb = new StringBuilder();
    for (TransitLeg leg : itinerary.getLegs())
      if (leg.isTransit())
      {
        final String trip = leg.getTripId();
        if (trip == null || trip.isEmpty())
          sb.append(leg.getLineName()).append('@').append(leg.getScheduledStartTime().getEpochSecond());
        else
          sb.append(trip);
        sb.append(':').append(leg.getFrom().getName()).append('>').append(leg.getTo().getName()).append('|');
      }
    return sb.length() > 0 ? sb.toString() : "direct:" + TransitItemFactory.key(itinerary);
  }

  /** Departure of the first vehicle (when the connection is gone), null without public transport. */
  @Nullable
  static Instant departure(@NonNull TransitItinerary itinerary)
  {
    final TransitLeg first = itinerary.getFirstTransitLeg();
    return first == null ? null : first.getStartTime();
  }

  /**
   * @param keep connections of |shown| that stay even if the answer does not have them any more, e.g. the open one or
   *     those of an earlier page.
   * @param replace gets a shown connection and its fresh version and tells which one to show.
   */
  @NonNull
  static ConnectionsMerge merge(@NonNull List<TransitItinerary> shown, @NonNull List<TransitItinerary> fresh,
                                @NonNull Predicate<TransitItinerary> keep,
                                @NonNull BinaryOperator<TransitItinerary> replace)
  {
    final Map<String, TransitItinerary> open = new LinkedHashMap<>();
    for (TransitItinerary itinerary : fresh)
      open.putIfAbsent(key(itinerary), itinerary);
    Instant freshStart = Instant.MAX;
    Instant freshEnd = Instant.MIN;
    for (TransitItinerary itinerary : fresh)
    {
      final Instant start = itinerary.getStartTime();
      freshStart = start.isBefore(freshStart) ? start : freshStart;
      freshEnd = start.isAfter(freshEnd) ? start : freshEnd;
    }

    boolean overlap = false;
    for (TransitItinerary itinerary : shown)
      overlap |= open.containsKey(key(itinerary));

    final List<TransitItinerary> result = new ArrayList<>();
    boolean keepsEarlier = false;
    boolean keepsLater = false;
    for (TransitItinerary itinerary : shown)
    {
      final TransitItinerary update = open.remove(key(itinerary));
      if (update != null)
      {
        result.add(replace.apply(itinerary, update));
        continue;
      }
      // Further pages; without a common connection there may be a gap in between (e.g. after hours in the background).
      final boolean later = overlap && itinerary.getStartTime().isAfter(freshEnd);
      if (!later && !keep.test(itinerary))
        continue;
      result.add(itinerary);
      keepsLater |= later;
      keepsEarlier |= overlap && itinerary.getStartTime().isBefore(freshStart);
    }
    for (TransitItinerary itinerary : open.values())
    {
      int i = result.size();
      while (i > 0 && result.get(i - 1).getStartTime().isAfter(itinerary.getStartTime()))
        --i;
      result.add(i, itinerary);
    }
    return new ConnectionsMerge(result, keepsEarlier, keepsLater);
  }

  /**
   * How far the entries of a list moved: the new minus the old position of the first old entry that is still there,
   * null if there is none (another list).
   */
  @Nullable
  public static Integer shift(@NonNull List<String> before, @NonNull List<String> after)
  {
    for (int i = 0; i < before.size(); ++i)
    {
      final int j = after.indexOf(before.get(i));
      if (j >= 0)
        return j - i;
    }
    return null;
  }
}
