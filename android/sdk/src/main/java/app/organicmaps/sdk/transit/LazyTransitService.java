package app.organicmaps.sdk.transit;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.sdk.util.concurrency.AsyncResult;
import java.time.Instant;
import java.util.List;
import java.util.function.Supplier;

/**
 * Creates the real service with the first request. The HTTP client and the generated API client are expensive to set up
 * and not needed by users without online public transport.
 */
public final class LazyTransitService implements TransitService
{
  @Nullable
  private Supplier<? extends TransitService> mFactory;
  @Nullable
  private TransitService mService;

  public LazyTransitService(@NonNull Supplier<? extends TransitService> factory)
  {
    mFactory = factory;
  }

  @NonNull
  private synchronized TransitService service()
  {
    if (mService == null)
    {
      mService = mFactory.get();
      mFactory = null;
    }
    return mService;
  }

  @NonNull
  @Override
  public AsyncResult<List<TransitStop>> reverseGeocodeStops(double lat, double lon)
  {
    return service().reverseGeocodeStops(lat, lon);
  }

  @NonNull
  @Override
  public AsyncResult<TransitDepartures> stopTimes(@NonNull String stopId, int limit)
  {
    return service().stopTimes(stopId, limit);
  }

  @NonNull
  @Override
  public AsyncResult<TransitDepartures> closestStopWithTimes(double lat, double lon, int limit)
  {
    return service().closestStopWithTimes(lat, lon, limit);
  }

  @NonNull
  @Override
  public AsyncResult<TransitPlan> plan(@NonNull TransitLocation from, @NonNull TransitLocation to,
                                       @Nullable Instant time, boolean arriveBy, @Nullable String pageCursor,
                                       @NonNull TransitRoutingOptions options)
  {
    return service().plan(from, to, time, arriveBy, pageCursor, options);
  }
}
