package app.organicmaps.transit;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/** One departure at a stop, already formatted. */
public final class DepartureItem
{
  @NonNull
  final LineBadge mBadge;
  @Nullable
  final String mDirection;
  @NonNull
  final String mTime;
  @NonNull
  final TransitFormatter.Delay mDelay;
  @Nullable
  final String mTrack;
  final boolean mTrackChanged;
  final boolean mCancelled;
  final boolean mDirectionChanged;
  // Set by the factory: a label of the source that changed the data (e.g. "DB") and a timetable hint.
  @Nullable
  String mSource;
  @Nullable
  String mNote;

  DepartureItem(@NonNull LineBadge badge, @Nullable String direction, boolean directionChanged, @NonNull String time,
                @NonNull TransitFormatter.Delay delay, @Nullable String track, boolean trackChanged, boolean cancelled)
  {
    mBadge = badge;
    mDirection = direction;
    mDirectionChanged = directionChanged;
    mTime = time;
    mDelay = delay;
    mTrack = track;
    mTrackChanged = trackChanged;
    mCancelled = cancelled;
  }

  @NonNull
  public LineBadge getBadge()
  {
    return mBadge;
  }

  @Nullable
  public String getDirection()
  {
    return mDirection;
  }

  /** True if realtime data cuts the trip short, so the direction differs from the timetable. */
  public boolean isDirectionChanged()
  {
    return mDirectionChanged;
  }

  /** Expected departure time (realtime if available). */
  @NonNull
  public String getTime()
  {
    return mTime;
  }

  @NonNull
  public TransitFormatter.Delay getDelay()
  {
    return mDelay;
  }

  @Nullable
  public String getTrack()
  {
    return mTrack;
  }

  public boolean isTrackChanged()
  {
    return mTrackChanged;
  }

  public boolean isCancelled()
  {
    return mCancelled;
  }

  /** E.g. "DB" if DB data (unofficial DB realtime) changed time, platform or cancellation; null otherwise. */
  @Nullable
  public String getSource()
  {
    return mSource;
  }

  /** E.g. "Timetable changed: 06:00 instead of 05:45"; null otherwise. */
  @Nullable
  public String getNote()
  {
    return mNote;
  }
}
