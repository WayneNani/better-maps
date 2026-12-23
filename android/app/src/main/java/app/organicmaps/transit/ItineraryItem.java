package app.organicmaps.transit;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.util.List;

/** One connection in the list: times, duration, transfers and line badges, already formatted. */
public final class ItineraryItem
{
  @NonNull
  final String mKey;
  @NonNull
  String mRidesKey;
  @NonNull
  final String mDeparture;
  @NonNull
  final TransitFormatter.Delay mDepartureDelay;
  @NonNull
  final String mArrival;
  @NonNull
  final TransitFormatter.Delay mArrivalDelay;
  final long mArrivalDayOffset;
  // Weekday of an arrival on another day than the departure, short ("Mi.") and in full; null on the same day.
  @Nullable
  String mArrivalDay;
  @Nullable
  String mArrivalDayLong;
  // Times for screen readers, with the delay in words, e.g. "23:56 (3 minutes late)".
  @NonNull
  String mDepartureSpoken;
  @NonNull
  String mArrivalSpoken;
  @NonNull
  final String mDuration;
  @NonNull
  final String mTransfers;
  @NonNull
  final List<LineBadge> mBadges;
  @Nullable
  final String mBoarding;
  final boolean mCancelled;
  final boolean mWalkOnly;
  final boolean mRealTime;
  @NonNull
  final ItineraryTimeline mTimeline;
  // Set once by the factory for a connection the user changed.
  @Nullable
  ChangeItem mChange;
  // Set by the factory if DB data (unofficial DB realtime) changed the connection: a warning or "times by DB".
  @Nullable
  String mDbNote;
  boolean mDbWarning;

  ItineraryItem(@NonNull String key, @NonNull String departure, @NonNull TransitFormatter.Delay departureDelay,
                @NonNull String arrival, @NonNull TransitFormatter.Delay arrivalDelay, long arrivalDayOffset,
                @NonNull String duration, @NonNull String transfers, @NonNull List<LineBadge> badges,
                @Nullable String boarding, boolean cancelled, boolean walkOnly, boolean realTime,
                @NonNull ItineraryTimeline timeline)
  {
    mKey = key;
    mRidesKey = key;
    mDeparture = departure;
    mDepartureDelay = departureDelay;
    mArrival = arrival;
    mArrivalDelay = arrivalDelay;
    mArrivalDayOffset = arrivalDayOffset;
    mDepartureSpoken = departure;
    mArrivalSpoken = arrival;
    mDuration = duration;
    mTransfers = transfers;
    mBadges = badges;
    mBoarding = boarding;
    mCancelled = cancelled;
    mWalkOnly = walkOnly;
    mRealTime = realTime;
    mTimeline = timeline;
  }

  /** Stable identity of the connection (server id). */
  @NonNull
  public String getKey()
  {
    return mKey;
  }

  /** Identity of the connection by its rides, the same after a refresh with other delays, for list diffing. */
  @NonNull
  public String getRidesKey()
  {
    return mRidesKey;
  }

  /** Expected departure at the start (including the walk to the first stop). */
  @NonNull
  public String getDeparture()
  {
    return mDeparture;
  }

  /** Delay of the first vehicle. */
  @NonNull
  public TransitFormatter.Delay getDepartureDelay()
  {
    return mDepartureDelay;
  }

  @NonNull
  public String getArrival()
  {
    return mArrival;
  }

  /** Delay of the last vehicle. */
  @NonNull
  public TransitFormatter.Delay getArrivalDelay()
  {
    return mArrivalDelay;
  }

  /** Days between departure and arrival (e.g. 1 after midnight), 0 on the same day. */
  public long getArrivalDayOffset()
  {
    return mArrivalDayOffset;
  }

  /** Short weekday of an arrival on another day, e.g. "Mi." (a "+1" would look like a delay); null on the same day. */
  @Nullable
  public String getArrivalDay()
  {
    return mArrivalDay;
  }

  /** The arrival with its weekday if it is on another day, e.g. "00:23 Mi.". */
  @NonNull
  public String getArrivalWithDay()
  {
    return mArrivalDay == null ? mArrival : mArrival + " " + mArrivalDay;
  }

  /** The departure for screen readers, with the delay in words, e.g. "23:56 (3 minutes late)". */
  @NonNull
  public String getDepartureSpoken()
  {
    return mDepartureSpoken;
  }

  /** The arrival for screen readers, with day and delay in words, e.g. "00:23 (Wednesday, 5 minutes late)". */
  @NonNull
  public String getArrivalSpoken()
  {
    return mArrivalSpoken;
  }

  @NonNull
  public String getDuration()
  {
    return mDuration;
  }

  @NonNull
  public String getTransfers()
  {
    return mTransfers;
  }

  /** Lines in travel order (without walking legs). */
  @NonNull
  public List<LineBadge> getBadges()
  {
    return mBadges;
  }

  /** First stop with transit and its track, e.g. "S+U Berlin Hauptbahnhof · Platform 15". */
  @Nullable
  public String getBoarding()
  {
    return mBoarding;
  }

  /** True if a vehicle of this connection is cancelled, i.e. it is not possible as planned. */
  public boolean isCancelled()
  {
    return mCancelled;
  }

  /** True for a connection without public transport (walking the whole way). */
  public boolean isWalkOnly()
  {
    return mWalkOnly;
  }

  public boolean isRealTime()
  {
    return mRealTime;
  }

  /** Rides and walks on the time axis, for the bar in the list and the column in the time grid. */
  @NonNull
  public ItineraryTimeline getTimeline()
  {
    return mTimeline;
  }

  /** How the user changed the found connection (another departure for one ride), null if unchanged. */
  @Nullable
  public ChangeItem getChange()
  {
    return mChange;
  }

  /** "Connection missed/at risk according to DB" or "Times according to DB"; null without DB data. */
  @Nullable
  public String getDbNote()
  {
    return mDbNote;
  }

  /** True if {@link #getDbNote()} is a warning about a change of trains. */
  public boolean isDbWarning()
  {
    return mDbWarning;
  }
}
