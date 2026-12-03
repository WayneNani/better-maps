package app.organicmaps.sdk.transit;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Copies of the (immutable) models with times, tracks and cancellations of another source laid over the feed's,
 * e.g. DB data over Transitous (see {@code app.organicmaps.sdk.transit.db}). The copies remember the source and the
 * feed's scheduled times where the other source changed the timetable.
 */
public final class TransitOverlays
{
  private TransitOverlays() {}

  /** Times and track of one stop according to another source; null fields are unknown (the feed's are kept). */
  public static final class StopUpdate
  {
    @Nullable
    final Instant mScheduledArrival;
    @Nullable
    final Instant mArrival;
    @Nullable
    final Instant mScheduledDeparture;
    @Nullable
    final Instant mDeparture;
    @Nullable
    final String mScheduledTrack;
    @Nullable
    final String mTrack;
    final boolean mCancelled;

    /**
     * @param arrival expected arrival (prognosis), null without realtime data; likewise departure and track.
     */
    public StopUpdate(@Nullable Instant scheduledArrival, @Nullable Instant arrival, @Nullable Instant scheduledDeparture,
                      @Nullable Instant departure, @Nullable String scheduledTrack, @Nullable String track,
                      boolean cancelled)
    {
      mScheduledArrival = scheduledArrival;
      mArrival = arrival;
      mScheduledDeparture = scheduledDeparture;
      mDeparture = departure;
      mScheduledTrack = emptyToNull(scheduledTrack);
      mTrack = emptyToNull(track);
      mCancelled = cancelled;
    }

    /** True if the source has a prognosis (realtime data) for this stop. */
    public boolean hasPrognosis()
    {
      return mArrival != null || mDeparture != null;
    }
  }

  /** The place with the update applied. Returns the same object if nothing changes. */
  @NonNull
  public static TransitPlace place(@NonNull TransitPlace place, @Nullable StopUpdate update)
  {
    if (update == null)
      return place;
    final TransitPlace copy = copy(place);
    if (place.mScheduledArrival != null || place.mArrival != null)
    {
      if (update.mScheduledArrival != null)
      {
        if (place.mScheduledArrival != null && !update.mScheduledArrival.equals(place.mScheduledArrival))
          copy.mFeedScheduledArrival =
              place.mFeedScheduledArrival != null ? place.mFeedScheduledArrival : place.mScheduledArrival;
        copy.mScheduledArrival = update.mScheduledArrival;
      }
      // Without a prognosis of the source the feed's expectation stays, unless the timetable moved.
      if (update.mArrival != null)
        copy.mArrival = update.mArrival;
      else if (!Objects.equals(copy.mScheduledArrival, place.mScheduledArrival) || copy.mArrival == null)
        copy.mArrival = copy.mScheduledArrival;
    }
    if (place.mScheduledDeparture != null || place.mDeparture != null)
    {
      if (update.mScheduledDeparture != null)
      {
        if (place.mScheduledDeparture != null && !update.mScheduledDeparture.equals(place.mScheduledDeparture))
          copy.mFeedScheduledDeparture =
              place.mFeedScheduledDeparture != null ? place.mFeedScheduledDeparture : place.mScheduledDeparture;
        copy.mScheduledDeparture = update.mScheduledDeparture;
      }
      if (update.mDeparture != null)
        copy.mDeparture = update.mDeparture;
      else if (!Objects.equals(copy.mScheduledDeparture, place.mScheduledDeparture) || copy.mDeparture == null)
        copy.mDeparture = copy.mScheduledDeparture;
    }
    if (update.mScheduledTrack != null)
    {
      copy.mScheduledTrack = update.mScheduledTrack;
      copy.mTrack = update.mTrack != null ? update.mTrack : update.mScheduledTrack;
    }
    copy.mCancelled = place.mCancelled || update.mCancelled;
    return sameData(place, copy) ? place : copy;
  }

  /**
   * The departure with the update of its stop applied, marked with the source if anything changed.
   *
   * @param tripCancelled the whole trip is cancelled according to the source.
   */
  @NonNull
  public static TransitDeparture departure(@NonNull TransitDeparture departure, @NonNull StopUpdate update,
                                           boolean tripCancelled, @NonNull String source)
  {
    final TransitPlace place = place(departure.mPlace, update);
    final boolean cancelled = departure.mCancelled || tripCancelled || place.mCancelled;
    if (place == departure.mPlace && cancelled == departure.mCancelled)
      return departure;
    final TransitDeparture copy = copy(departure);
    copy.mPlace = place;
    copy.mCancelled = cancelled;
    copy.mRealTime = departure.mRealTime || update.hasPrognosis();
    copy.mRealtimeSource = source;
    return copy;
  }

  /** Departures with some of them replaced (same order and paging). */
  @NonNull
  public static TransitDepartures departures(@NonNull TransitDepartures original, @NonNull List<TransitDeparture> departures)
  {
    final TransitDepartures copy = new TransitDepartures();
    copy.mStop = original.mStop;
    copy.mDepartures = Collections.unmodifiableList(new ArrayList<>(departures));
    copy.mPreviousPageCursor = original.mPreviousPageCursor;
    copy.mNextPageCursor = original.mNextPageCursor;
    return copy;
  }

  /**
   * The ride with the updates of its stops applied, marked with the source if anything changed. Start and end of the
   * leg follow the departure at {@code from} and the arrival at {@code to}.
   *
   * @param intermediates updates of the intermediate stops in their order (null entries: unknown); may be empty.
   * @param tripCancelled the whole trip is cancelled according to the source.
   * @param alerts messages of the source to show with the leg (added to the feed's).
   */
  @NonNull
  public static TransitLeg leg(@NonNull TransitLeg leg, @Nullable StopUpdate from, @Nullable StopUpdate to,
                               @NonNull List<StopUpdate> intermediates, boolean tripCancelled,
                               @NonNull List<String> alerts, @NonNull String source)
  {
    final TransitPlace fromPlace = place(leg.mFrom, from);
    final TransitPlace toPlace = place(leg.mTo, to);
    List<TransitPlace> stops = leg.mIntermediateStops;
    if (!intermediates.isEmpty() && intermediates.size() == stops.size())
    {
      final List<TransitPlace> updated = new ArrayList<>(stops.size());
      boolean changed = false;
      for (int i = 0; i < stops.size(); ++i)
      {
        final TransitPlace stop = place(stops.get(i), intermediates.get(i));
        changed |= stop != stops.get(i);
        updated.add(stop);
      }
      if (changed)
        stops = Collections.unmodifiableList(updated);
    }
    final boolean cancelled =
        leg.mCancelled || tripCancelled || fromPlace.mCancelled || toPlace.mCancelled;
    final List<String> newAlerts = new ArrayList<>(leg.mAlerts);
    for (String alert : alerts)
      if (!newAlerts.contains(alert))
        newAlerts.add(alert);
    if (fromPlace == leg.mFrom && toPlace == leg.mTo && stops == leg.mIntermediateStops
        && cancelled == leg.mCancelled && newAlerts.size() == leg.mAlerts.size())
      return leg;

    final TransitLeg copy = copy(leg);
    copy.mFrom = fromPlace;
    copy.mTo = toPlace;
    copy.mIntermediateStops = stops;
    copy.mCancelled = cancelled;
    copy.mAlerts = Collections.unmodifiableList(newAlerts);
    copy.mRealtimeSource = source;
    copy.mRealTime = leg.mRealTime || (from != null && from.hasPrognosis()) || (to != null && to.hasPrognosis());
    if (fromPlace.mDeparture != null)
      copy.mStartTime = fromPlace.mDeparture;
    if (fromPlace.mScheduledDeparture != null)
      copy.mScheduledStartTime = fromPlace.mScheduledDeparture;
    if (toPlace.mArrival != null)
      copy.mEndTime = toPlace.mArrival;
    if (toPlace.mScheduledArrival != null)
      copy.mScheduledEndTime = toPlace.mScheduledArrival;
    copy.mDurationSeconds = Math.max(0, Duration.between(copy.mStartTime, copy.mEndTime).getSeconds());
    return copy;
  }

  /** The leg with the given transfer risk (the same object if it has it already). */
  @NonNull
  public static TransitLeg withTransferRisk(@NonNull TransitLeg leg, @NonNull TransitLeg.TransferRisk risk,
                                            @Nullable String source)
  {
    if (leg.mTransferRisk == risk)
      return leg;
    final TransitLeg copy = copy(leg);
    copy.mTransferRisk = risk;
    if (risk != TransitLeg.TransferRisk.NONE && copy.mRealtimeSource == null)
      copy.mRealtimeSource = source;
    return copy;
  }

  /**
   * The itinerary with other legs: same id and transfers, start and end from the legs.
   */
  @NonNull
  public static TransitItinerary itinerary(@NonNull TransitItinerary original, @NonNull List<TransitLeg> legs)
  {
    if (legs.isEmpty())
      throw new IllegalArgumentException("An itinerary needs at least one leg");
    final TransitItinerary copy = new TransitItinerary();
    copy.mId = original.mId;
    copy.mTransfers = original.mTransfers;
    copy.mLegs = Collections.unmodifiableList(new ArrayList<>(legs));
    copy.mStartTime = legs.get(0).mStartTime;
    copy.mEndTime = legs.get(legs.size() - 1).mEndTime;
    copy.mDurationSeconds = Math.max(0, Duration.between(copy.mStartTime, copy.mEndTime).getSeconds());
    return copy;
  }

  @NonNull
  static TransitPlace copy(@NonNull TransitPlace place)
  {
    final TransitPlace copy = new TransitPlace();
    copy.mName = place.mName;
    copy.mStopId = place.mStopId;
    copy.mLat = place.mLat;
    copy.mLon = place.mLon;
    copy.mTimeZone = place.mTimeZone;
    copy.mArrival = place.mArrival;
    copy.mScheduledArrival = place.mScheduledArrival;
    copy.mDeparture = place.mDeparture;
    copy.mScheduledDeparture = place.mScheduledDeparture;
    copy.mTrack = place.mTrack;
    copy.mScheduledTrack = place.mScheduledTrack;
    copy.mCancelled = place.mCancelled;
    copy.mFeedScheduledArrival = place.mFeedScheduledArrival;
    copy.mFeedScheduledDeparture = place.mFeedScheduledDeparture;
    return copy;
  }

  private static boolean sameData(@NonNull TransitPlace a, @NonNull TransitPlace b)
  {
    return Objects.equals(a.mArrival, b.mArrival) && Objects.equals(a.mScheduledArrival, b.mScheduledArrival)
 && Objects.equals(a.mDeparture, b.mDeparture) && Objects.equals(a.mScheduledDeparture, b.mScheduledDeparture)
 && Objects.equals(a.mTrack, b.mTrack) && Objects.equals(a.mScheduledTrack, b.mScheduledTrack)
 && a.mCancelled == b.mCancelled;
  }

  @NonNull
  private static TransitDeparture copy(@NonNull TransitDeparture d)
  {
    final TransitDeparture copy = new TransitDeparture();
    copy.mMode = d.mMode;
    copy.mPlace = d.mPlace;
    copy.mRouteShortName = d.mRouteShortName;
    copy.mDisplayName = d.mDisplayName;
    copy.mHeadsign = d.mHeadsign;
    copy.mDirection = d.mDirection;
    copy.mScheduledDirection = d.mScheduledDirection;
    copy.mShortened = d.mShortened;
    copy.mAgencyName = d.mAgencyName;
    copy.mRouteColor = d.mRouteColor;
    copy.mRouteTextColor = d.mRouteTextColor;
    copy.mTripId = d.mTripId;
    copy.mRealTime = d.mRealTime;
    copy.mCancelled = d.mCancelled;
    copy.mTripShortName = d.mTripShortName;
    copy.mRealtimeSource = d.mRealtimeSource;
    return copy;
  }

  @NonNull
  private static TransitLeg copy(@NonNull TransitLeg leg)
  {
    // A shift by zero copies all fields.
    return TransitItineraries.startingAt(leg, leg.mStartTime);
  }

  @Nullable
  private static String emptyToNull(@Nullable String s)
  {
    return s == null || s.trim().isEmpty() ? null : s.trim();
  }
}
