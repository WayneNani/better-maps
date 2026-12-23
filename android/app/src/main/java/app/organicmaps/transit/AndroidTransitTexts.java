package app.organicmaps.transit;

import android.content.Context;
import android.content.res.Resources;
import androidx.annotation.NonNull;
import app.organicmaps.R;
import app.organicmaps.sdk.util.StringUtils;

/** {@link TransitTexts} from Android resources. */
public final class AndroidTransitTexts implements TransitTexts
{
  @NonNull
  private final Context mContext;
  @NonNull
  private final Resources mResources;

  public AndroidTransitTexts(@NonNull Context context)
  {
    mContext = context;
    mResources = context.getResources();
  }

  @NonNull
  @Override
  public String minutes(long minutes)
  {
    return mResources.getString(R.string.transit_minutes, minutes);
  }

  @NonNull
  @Override
  public String hoursMinutes(long hours, long minutes)
  {
    if (minutes == 0)
      return mResources.getString(R.string.transit_hours, hours);
    return mResources.getString(R.string.transit_hours_minutes, hours, minutes);
  }

  @NonNull
  @Override
  public String transfers(int transfers)
  {
    if (transfers == 0)
      return mResources.getString(R.string.transit_direct);
    return mResources.getQuantityString(R.plurals.transit_transfers, transfers, transfers);
  }

  @NonNull
  @Override
  public String departNow()
  {
    return mResources.getString(R.string.transit_depart_now);
  }

  @NonNull
  @Override
  public String departAt(@NonNull String time)
  {
    return mResources.getString(R.string.transit_depart_at, time);
  }

  @NonNull
  @Override
  public String arriveBy(@NonNull String time)
  {
    return mResources.getString(R.string.transit_arrive_by, time);
  }

  @NonNull
  @Override
  public String track(@NonNull String track)
  {
    return mResources.getString(R.string.transit_track, track);
  }

  @NonNull
  @Override
  public String busStop(@NonNull String track)
  {
    return mResources.getString(R.string.transit_bus_stop, track);
  }

  @NonNull
  @Override
  public String late(long minutes)
  {
    return mResources.getQuantityString(R.plurals.transit_spoken_late, (int) minutes, (int) minutes);
  }

  @NonNull
  @Override
  public String early(long minutes)
  {
    return mResources.getQuantityString(R.plurals.transit_spoken_early, (int) minutes, (int) minutes);
  }

  @NonNull
  @Override
  public String onTime()
  {
    return mResources.getString(R.string.transit_spoken_on_time);
  }

  @NonNull
  @Override
  public String walk(@NonNull String duration, @NonNull String distance)
  {
    if (distance.isEmpty())
      return mResources.getString(R.string.transit_walk, duration);
    return mResources.getString(R.string.transit_walk_distance, duration, distance);
  }

  @NonNull
  @Override
  public String distance(double meters)
  {
    // Uses the unit system chosen in the settings.
    return StringUtils.nativeFormatDistance(meters).toString(mContext);
  }

  @NonNull
  @Override
  public String start()
  {
    return mResources.getString(R.string.transit_start);
  }

  @NonNull
  @Override
  public String destination()
  {
    return mResources.getString(R.string.transit_destination);
  }

  @NonNull
  @Override
  public String stops(int count)
  {
    return mResources.getQuantityString(R.plurals.transit_stops, count, count);
  }

  @NonNull
  @Override
  public String searching()
  {
    return mResources.getString(R.string.transit_searching);
  }

  @NonNull
  @Override
  public String noConnections()
  {
    return mResources.getString(R.string.transit_no_connections);
  }

  @NonNull
  @Override
  public String connections(int count)
  {
    return mResources.getQuantityString(R.plurals.transit_connections, count, count);
  }

  @NonNull
  @Override
  public String myPosition()
  {
    return mResources.getString(R.string.transit_my_position);
  }

  @NonNull
  @Override
  public String inTime(@NonNull String duration)
  {
    return mResources.getString(R.string.transit_in_time, duration);
  }

  @NonNull
  @Override
  public String departingNow()
  {
    return mResources.getString(R.string.transit_departing_now);
  }

  @NonNull
  @Override
  public String onTheWay()
  {
    return mResources.getString(R.string.transit_on_the_way);
  }

  @NonNull
  @Override
  public String shortenedDirection(@NonNull String direction, @NonNull String scheduledDirection)
  {
    return mResources.getString(R.string.transit_direction_shortened, direction, scheduledDirection);
  }

  @NonNull
  @Override
  public String dbSource()
  {
    return mResources.getString(R.string.db_overlay_source);
  }

  @NonNull
  @Override
  public String timetableChanged(@NonNull String time, @NonNull String feedTime)
  {
    return mResources.getString(R.string.db_overlay_timetable_changed, time, feedTime);
  }

  @NonNull
  @Override
  public String transferAtRisk()
  {
    return mResources.getString(R.string.db_overlay_transfer_at_risk);
  }

  @NonNull
  @Override
  public String transferMissed()
  {
    return mResources.getString(R.string.db_overlay_transfer_missed);
  }

  @NonNull
  @Override
  public String accordingToDb()
  {
    return mResources.getString(R.string.db_overlay_according_to_db);
  }
}
