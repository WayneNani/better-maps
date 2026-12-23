package app.organicmaps.transit;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.sdk.transit.TransitDeparture;
import app.organicmaps.sdk.transit.TransitItinerary;
import app.organicmaps.sdk.transit.TransitLeg;
import app.organicmaps.sdk.transit.TransitMode;
import app.organicmaps.sdk.transit.TransitPlace;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/** Converts SDK models to formatted view models. */
public final class TransitItemFactory
{
  @NonNull
  private final TransitFormatter mFormatter;

  public TransitItemFactory(@NonNull TransitFormatter formatter)
  {
    mFormatter = formatter;
  }

  @NonNull
  public TransitFormatter getFormatter()
  {
    return mFormatter;
  }

  @NonNull
  public static LineBadge badge(@NonNull TransitLeg leg)
  {
    return LineBadge.create(leg.getLineName(), leg.getMode(), leg.getRouteColor(), leg.getRouteTextColor());
  }

  @NonNull
  public static LineBadge badge(@NonNull TransitDeparture departure)
  {
    return LineBadge.create(departure.getLineName(), departure.getMode(), departure.getRouteColor(),
                            departure.getRouteTextColor());
  }

  @NonNull
  public ItineraryItem itinerary(@NonNull TransitItinerary itinerary)
  {
    final List<LineBadge> badges = new ArrayList<>();
    for (TransitLeg leg : itinerary.getLegs())
      if (leg.isTransit())
        badges.add(badge(leg));

    final TransitLeg first = itinerary.getFirstTransitLeg();
    final TransitLeg last = itinerary.getLastTransitLeg();
    final String startZone = itinerary.getLegs().isEmpty() ? null : itinerary.getLegs().get(0).getFrom().getTimeZone();
    final String endZone = itinerary.getLegs().isEmpty()
                             ? null
                             : itinerary.getLegs().get(itinerary.getLegs().size() - 1).getTo().getTimeZone();

    String boarding = null;
    if (first != null)
    {
      boarding = mFormatter.placeName(first.getFrom());
      final String track = first.getFrom().getTrack();
      if (track != null && !track.isEmpty())
        boarding += " · " + track(track, first.getMode());
    }

    final boolean transit = first != null;
    final ItineraryItem item = new ItineraryItem(
        key(itinerary), mFormatter.formatTime(itinerary.getStartTime(), startZone),
        transit ? mFormatter.delay(first.getDepartureDelaySeconds(), first.isRealTime())
                : TransitFormatter.Delay.UNKNOWN,
        mFormatter.formatTime(itinerary.getEndTime(), endZone),
        transit ? mFormatter.delay(last.getArrivalDelaySeconds(), last.isRealTime()) : TransitFormatter.Delay.UNKNOWN,
        mFormatter.dayOffset(itinerary.getStartTime(), itinerary.getEndTime(), endZone),
        mFormatter.formatDuration(itinerary.getDurationSeconds()), mFormatter.formatTransfers(itinerary.getTransfers()),
        Collections.unmodifiableList(badges), boarding, itinerary.isCancelled(), !transit, itinerary.hasRealTime(),
        ItineraryTimeline.of(itinerary));
    item.mRidesKey = ConnectionsMerge.key(itinerary);
    if (item.mArrivalDayOffset > 0)
    {
      item.mArrivalDay = mFormatter.formatWeekday(itinerary.getEndTime(), endZone, false);
      item.mArrivalDayLong = mFormatter.formatWeekday(itinerary.getEndTime(), endZone, true);
    }
    item.mDepartureSpoken = mFormatter.spokenTime(item.mDeparture, null, item.mDepartureDelay);
    item.mArrivalSpoken = mFormatter.spokenTime(item.mArrival, item.mArrivalDayLong, item.mArrivalDelay);
    dbNote(item, itinerary);
    return item;
  }

  /** The worst transfer warning of DB data, or "times according to DB" if DB changed a ride. */
  private void dbNote(@NonNull ItineraryItem item, @NonNull TransitItinerary itinerary)
  {
    boolean db = false;
    TransitLeg.TransferRisk worst = TransitLeg.TransferRisk.NONE;
    for (TransitLeg leg : itinerary.getLegs())
    {
      db |= leg.getRealtimeSource() != null;
      if (leg.getTransferRisk().ordinal() > worst.ordinal())
        worst = leg.getTransferRisk();
    }
    if (worst != TransitLeg.TransferRisk.NONE)
    {
      item.mDbNote = transferWarning(worst);
      item.mDbWarning = true;
    }
    else if (db)
      item.mDbNote = mFormatter.getTexts().accordingToDb();
  }

  @Nullable
  private String transferWarning(@NonNull TransitLeg.TransferRisk risk)
  {
    switch (risk)
    {
    case MISSED: return mFormatter.getTexts().transferMissed();
    case AT_RISK: return mFormatter.getTexts().transferAtRisk();
    default: return null;
    }
  }

  /** "Timetable changed: 06:00 instead of 05:45" if another source moved the time, else null. */
  @Nullable
  private String timetableNote(@Nullable Instant time, @Nullable Instant feedTime, @Nullable String zone)
  {
    if (time == null || feedTime == null || time.equals(feedTime))
      return null;
    final String now = mFormatter.formatTime(time, zone);
    final String before = mFormatter.formatTime(feedTime, zone);
    return now.equals(before) ? null : mFormatter.getTexts().timetableChanged(now, before);
  }

  /** A connection the user may have changed: the changed one with what was changed. */
  @NonNull
  public ItineraryItem itinerary(@NonNull TransitItinerary original, @NonNull LegChoices choices)
  {
    final LegChoices.Change change = choices.getChange(original);
    final ItineraryItem item = itinerary(change != null ? change.getCurrent() : original);
    if (change != null)
    {
      item.mChange = change(change);
      item.mRidesKey = ConnectionsMerge.key(original);
    }
    return item;
  }

  @NonNull
  ChangeItem change(@NonNull LegChoices.Change change)
  {
    final TransitItinerary current = change.getCurrent();
    final TransitItinerary original = change.getOriginal();
    final List<TransitLeg> legs = current.getLegs();
    final String endZone = legs.get(legs.size() - 1).getTo().getTimeZone();
    final long delay = Math.floorDiv(current.getEndTime().getEpochSecond() - original.getEndTime().getEpochSecond(), 60);
    final TransitLeg missed = change.getMissedLeg();
    return new ChangeItem(change.getRide().getPosition(), change.getRide().getNumber(), change.isReplanned(),
                          missed != null ? missed.getLineName() : null,
                          mFormatter.formatTime(current.getEndTime(), endZone), delay, change.getRestLegIndex());
  }

  /**
   * The alternatives of the open ride.
   *
   * @param connection index of the connection in the list.
   * @param shown the connection as shown (maybe changed).
   * @param legIndex index of the open ride in {@code shown}.
   * @param selected the option that {@code shown} uses.
   */
  @NonNull
  public AlternativesItem alternatives(@NonNull LegChoices.Session session, int connection,
                                       @NonNull TransitItinerary shown, int legIndex,
                                       @Nullable LegAlternatives.Option selected)
  {
    final LegAlternatives.Ride ride = session.getRide();
    final TransitLeg next = ride.getNextLeg();
    final long transfer = ride.getTransferSeconds();
    final List<AlternativesItem.Chip> chips = new ArrayList<>();
    for (LegAlternatives.Option option : session.getOptions())
    {
      final TransitLeg leg = option.getRide();
      final Long buffer = option.getBufferSeconds();
      final List<TransitLeg> optionLegs = option.getLegs();
      chips.add(new AlternativesItem.Chip(
          mFormatter.formatTime(option.getDeparture(), leg.getFrom().getTimeZone()),
          option.getDeparture().getEpochSecond(), badge(leg), option.getStatus(),
          buffer == null ? 0 : Math.floorDiv(buffer, 60),
          mFormatter.formatTime(option.getArrival(), optionLegs.get(optionLegs.size() - 1).getTo().getTimeZone()),
          option.getArrival().getEpochSecond(), mFormatter.placeName(leg.getFrom()), option == selected, option.getKey().equals(session.getPendingKey()),
          option.isCurrent()));
    }
    return new AlternativesItem(connection, legIndex, ride.getPosition(), ride.getNumber(),
                                next != null ? next.getLineName() : null,
                                next != null && transfer > 0 ? mFormatter.formatDuration(transfer) : null,
                                session.isLoading(), session.getError(), chips, session.getRestError());
  }

  /** Server id, or a key from times and lines for servers without ids. */
  @NonNull
  public static String key(@NonNull TransitItinerary itinerary)
  {
    if (!itinerary.getId().isEmpty())
      return itinerary.getId();
    final StringBuilder sb = new StringBuilder();
    sb.append(itinerary.getStartTime().getEpochSecond()).append('-').append(itinerary.getEndTime().getEpochSecond());
    for (TransitLeg leg : itinerary.getLegs())
      sb.append('-').append(leg.getMode()).append(':').append(leg.getLineName());
    return sb.toString();
  }

  @NonNull
  public List<LegItem> legs(@NonNull TransitItinerary itinerary, @NonNull Set<Integer> expanded)
  {
    final List<LegItem> result = new ArrayList<>();
    final List<TransitLeg> legs = itinerary.getLegs();
    for (int i = 0; i < legs.size(); ++i)
    {
      final TransitLeg leg = legs.get(i);
      // Very short transfers within a station (a few meters) only add noise.
      if (leg.isWalk() && leg.getDurationSeconds() < 60 && i > 0 && i < legs.size() - 1)
        continue;
      result.add(leg(i, leg, expanded.contains(i)));
    }
    return Collections.unmodifiableList(result);
  }

  @NonNull
  LegItem leg(int index, @NonNull TransitLeg leg, boolean expanded)
  {
    final TransitPlace from = leg.getFrom();
    final TransitPlace to = leg.getTo();
    final String duration = mFormatter.formatDuration(leg.getDurationSeconds());
    final LegItem.Type type =
        leg.isTransit() ? LegItem.Type.TRANSIT : (leg.isWalk() ? LegItem.Type.WALK : LegItem.Type.OTHER);

    final List<LegItem.Stop> stops = new ArrayList<>();
    String summary;
    if (type == LegItem.Type.TRANSIT)
    {
      for (TransitPlace stop : leg.getIntermediateStops())
      {
        final Instant time = stop.getDeparture() != null ? stop.getDeparture() : stop.getArrival();
        final Long delay =
            stop.getDeparture() != null ? stop.getDepartureDelaySeconds() : stop.getArrivalDelaySeconds();
        stops.add(new LegItem.Stop(stop.getName(), mFormatter.formatTime(time, stop.getTimeZone()),
                                   mFormatter.delay(delay, leg.isRealTime()), stop.isCancelled()));
      }
      summary = duration;
      if (!stops.isEmpty())
        summary += " · " + mFormatter.getTexts().stops(stops.size() + 1);
    }
    else
    {
      final Double meters = leg.getDistanceMeters();
      summary = mFormatter.getTexts().walk(duration, meters != null ? mFormatter.getTexts().distance(meters) : "");
    }

    final LegItem item = new LegItem(index, type, type == LegItem.Type.TRANSIT ? badge(leg) : null, leg.getDirection(),
                       mFormatter.placeName(from), mFormatter.placeName(to),
                       mFormatter.formatTime(leg.getStartTime(), from.getTimeZone()),
                       type == LegItem.Type.TRANSIT ? mFormatter.delay(leg.getDepartureDelaySeconds(), leg.isRealTime())
                                                    : TransitFormatter.Delay.UNKNOWN,
                       mFormatter.formatTime(leg.getEndTime(), to.getTimeZone()),
                       type == LegItem.Type.TRANSIT ? mFormatter.delay(leg.getArrivalDelaySeconds(), leg.isRealTime())
                                                    : TransitFormatter.Delay.UNKNOWN,
                       track(from.getTrack(), leg.getMode()), from.isTrackChanged(),
                       track(to.getTrack(), leg.getMode()), to.isTrackChanged(),
                       summary, Collections.unmodifiableList(stops), expanded && !stops.isEmpty(), leg.isCancelled(),
                       leg.getAlerts(), leg.getAgencyName());
    if (leg.getRealtimeSource() != null)
    {
      item.mSource = mFormatter.getTexts().dbSource();
      String note = timetableNote(from.getScheduledDeparture(), from.getFeedScheduledDeparture(), from.getTimeZone());
      if (note == null)
        note = timetableNote(to.getScheduledArrival(), to.getFeedScheduledArrival(), to.getTimeZone());
      item.mNote = note;
    }
    item.mTransferWarning = transferWarning(leg.getTransferRisk());
    return item;
  }

  @NonNull
  public DepartureItem departure(@NonNull TransitDeparture departure)
  {
    final TransitPlace place = departure.getPlace();
    String direction = departure.getDirection();
    final String scheduled = departure.getScheduledDirection();
    if (departure.isShortened() && direction != null && scheduled != null)
      direction = mFormatter.getTexts().shortenedDirection(direction, scheduled);
    final DepartureItem item = new DepartureItem(badge(departure), direction, departure.isShortened(),
                             mFormatter.formatTime(departure.getDeparture(), place.getTimeZone()),
                             mFormatter.delay(departure.getDelaySeconds(), departure.isRealTime()),
                             track(place.getTrack(), departure.getMode()), place.isTrackChanged(), departure.isCancelled());
    if (departure.getRealtimeSource() != null)
    {
      item.mSource = mFormatter.getTexts().dbSource();
      item.mNote = timetableNote(place.getScheduledDeparture(), place.getFeedScheduledDeparture(), place.getTimeZone());
    }
    return item;
  }

  @Nullable
  private String track(@Nullable String track, @NonNull TransitMode mode)
  {
    if (track == null || track.isEmpty())
      return null;
    return switch (mode)
    {
      case BUS, COACH, TRAM -> mFormatter.getTexts().busStop(track);
      default -> mFormatter.getTexts().track(track);
    };
  }
}
