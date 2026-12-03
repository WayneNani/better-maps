package app.organicmaps.sdk.transit.db;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.sdk.util.concurrency.AsyncResult;
import java.time.Instant;

/** The DB overlay server (services/db-overlay); {@link DbOverlayClient} or a fake in tests. */
public interface DbOverlayApi
{
  /** A running request that can be cancelled (its result then never completes). */
  interface Call<T>
  {
    @NonNull
    AsyncResult<T> result();

    void cancel();
  }

  /** A stop of the feed: name and coordinates (the server finds the DB station). */
  final class StopQuery
  {
    @NonNull
    public final String name;
    public final double lat;
    public final double lon;

    /** Coordinates NaN (or 0/0, which models use for "unknown") are left out. */
    public StopQuery(@NonNull String name, double lat, double lon)
    {
      final boolean unknown = Double.isNaN(lat) || Double.isNaN(lon) || (lat == 0 && lon == 0);
      this.name = name;
      this.lat = unknown ? Double.NaN : lat;
      this.lon = unknown ? Double.NaN : lon;
    }

    public boolean isValid()
    {
      return !name.trim().isEmpty() || (!Double.isNaN(lat) && !Double.isNaN(lon));
    }

    /** Groups platforms of one stop (about 100 m) for caching. */
    @NonNull
    public String key()
    {
      return name.trim() + "|" + Math.round(lat * 1000) + "," + Math.round(lon * 1000);
    }
  }

  /** Departures at the stop from {@code when} on, for up to {@code minutes} (at most 60). */
  @NonNull
  Call<DbData.Departures> departures(@NonNull StopQuery stop, @NonNull Instant when, int minutes);

  /**
   * The run of a train found at a stop.
   *
   * @param number train number, e.g. "523".
   * @param category e.g. "ICE", may be null.
   * @param date start day of the trip (yyyy-mm-dd) according to the feed, may be null.
   * @param time scheduled time at the stop according to the feed.
   */
  @NonNull
  Call<DbData.Trip> trip(@NonNull String number, @Nullable String category, @Nullable String date,
                         @NonNull Instant time, @NonNull StopQuery stop);
}
