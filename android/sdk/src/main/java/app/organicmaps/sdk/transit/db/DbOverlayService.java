package app.organicmaps.sdk.transit.db;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import app.organicmaps.sdk.transit.TransitDeparture;
import app.organicmaps.sdk.transit.TransitDepartures;
import app.organicmaps.sdk.transit.TransitItinerary;
import app.organicmaps.sdk.transit.TransitLeg;
import app.organicmaps.sdk.transit.TransitPlace;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Asks the DB overlay server for the trains on screen and lays its data over the feed's: requests only for DB
 * trains, identical trains of several connections once, at most {@link #MAX_CONCURRENT} at a time, answers cached
 * for {@link #CACHE_SECONDS}. Every failure is silent (the feed's data stays); after "unavailable" (DB blocks the
 * server) or "unauthorized" no requests are sent for a while. All methods and callbacks run on one thread (the main
 * thread; the API delivers its results there).
 */
public final class DbOverlayService
{
  static final long CACHE_SECONDS = 60;
  static final int MAX_CONCURRENT = 3;
  static final int MAX_CACHE_ENTRIES = 200;
  /** Pause after "unavailable" without Retry-After, and after "unauthorized" (wrong token). */
  static final long PAUSE_SECONDS = 5 * 60;
  /** The departure board starts this long before the first DB train (DB may have moved it earlier). */
  static final long BOARD_LEAD_SECONDS = 10 * 60;

  public interface Clock
  {
    @NonNull
    Instant now();
  }

  public interface Cancellable
  {
    void cancel();
  }

  public interface DeparturesListener
  {
    /** The departures with DB data; only called if DB changed something. */
    void onOverlaid(@NonNull TransitDepartures overlaid);
  }

  public interface ItineraryListener
  {
    /** One connection with DB data; only called if DB changed something. */
    void onOverlaid(@NonNull TransitItinerary original, @NonNull TransitItinerary overlaid);
  }

  private static final Cancellable NOTHING = () -> {};

  @NonNull
  private final DbOverlayApi mApi;
  @NonNull
  private final Clock mClock;
  private final LinkedHashMap<String, CacheEntry> mCache = new LinkedHashMap<>(16, 0.75f, true);
  @NonNull
  private Instant mPausedUntil = Instant.EPOCH;
  private int mRequests;

  private static final class CacheEntry
  {
    @Nullable
    final Object mValue; // DbData.Departures, DbData.Trip or null (not found)
    @NonNull
    final Instant mExpires;

    CacheEntry(@Nullable Object value, @NonNull Instant expires)
    {
      mValue = value;
      mExpires = expires;
    }
  }

  public DbOverlayService(@NonNull DbOverlayApi api, @NonNull Clock clock)
  {
    mApi = api;
    mClock = clock;
  }

  /** Requests sent so far (for tests). */
  @VisibleForTesting
  int getRequestCount()
  {
    return mRequests;
  }

  /** True while requests are paused after the server said "unavailable" or "unauthorized". */
  public boolean isPaused()
  {
    return mClock.now().isBefore(mPausedUntil);
  }

  /** Lays DB departures over the DB trains among the departures. */
  @NonNull
  public Cancellable departures(@NonNull TransitDepartures departures, @NonNull DeparturesListener listener)
  {
    Instant first = null;
    TransitPlace place = null;
    for (TransitDeparture d : departures.getDepartures())
    {
      if (!DbOverlay.isCandidate(d))
        continue;
      final Instant t = d.getScheduledDeparture();
      if (first == null || t.isBefore(first))
        first = t;
      if (place == null)
        place = d.getPlace();
    }
    if (first == null || isPaused())
      return NOTHING;
    final TransitPlace stop = departures.getStop().getName().isEmpty() ? place : departures.getStop();
    final DbOverlayApi.StopQuery query = new DbOverlayApi.StopQuery(stop.getName(), stop.getLat(), stop.getLon());
    if (!query.isValid())
      return NOTHING;
    final Instant when = first.minusSeconds(BOARD_LEAD_SECONDS);
    final String key = "dep|" + query.key() + "|" + when.getEpochSecond() / 60;
    final CacheEntry cached = cached(key);
    if (cached != null)
    {
      if (cached.mValue != null)
        deliver(departures, (DbData.Departures) cached.mValue, listener);
      return NOTHING;
    }
    ++mRequests;
    final DbOverlayApi.Call<DbData.Departures> call = mApi.departures(query, when, 60);
    final boolean[] cancelled = {false};
    call.result()
        .onSuccess(board -> {
          put(key, board);
          if (!cancelled[0])
            deliver(departures, board, listener);
        })
        .onFailure(this::onFailure);
    return () -> {
      cancelled[0] = true;
      call.cancel();
    };
  }

  private static void deliver(@NonNull TransitDepartures departures, @NonNull DbData.Departures board,
                              @NonNull DeparturesListener listener)
  {
    final TransitDepartures overlaid = DbOverlay.apply(departures, board);
    if (overlaid != departures)
      listener.onOverlaid(overlaid);
  }

  /** A train of a ride, as asked from the server. */
  private static final class TrainQuery
  {
    @NonNull
    final String mKey;
    @NonNull
    final String mNumber;
    @Nullable
    final String mCategory;
    @Nullable
    final String mDate;
    @NonNull
    final Instant mTime;
    @NonNull
    final DbOverlayApi.StopQuery mStop;

    TrainQuery(@NonNull String number, @Nullable String category, @Nullable String date, @NonNull Instant time,
               @NonNull DbOverlayApi.StopQuery stop)
    {
      mNumber = number;
      mCategory = category;
      mDate = date;
      mTime = time;
      mStop = stop;
      mKey = "trip|" + number + "|" + date + "|" + time.getEpochSecond() + "|" + stop.key();
    }
  }

  @Nullable
  static TrainQuery query(@NonNull TransitLeg leg)
  {
    if (!DbOverlay.isCandidate(leg))
      return null;
    final DbTrain train = DbTrain.of(leg);
    final TransitPlace from = leg.getFrom();
    final Instant time = from.getScheduledDeparture() != null ? from.getScheduledDeparture() : leg.getScheduledStartTime();
    final DbOverlayApi.StopQuery stop = new DbOverlayApi.StopQuery(from.getName(), from.getLat(), from.getLon());
    if (train.getNumber() == null || !stop.isValid() || time.equals(Instant.EPOCH))
      return null;
    return new TrainQuery(train.getNumber(), train.getCategory(), DbTrain.serviceDate(leg.getTripId()), time, stop);
  }

  /** Lays DB train runs over the DB rides of the connections; each changed connection is reported once. */
  @NonNull
  public Cancellable itineraries(@NonNull List<TransitItinerary> itineraries, @NonNull ItineraryListener listener)
  {
    final Session session = new Session(listener);
    for (TransitItinerary itinerary : itineraries)
    {
      final Map<Integer, String> keys = new HashMap<>();
      final List<TransitLeg> legs = itinerary.getLegs();
      for (int i = 0; i < legs.size(); ++i)
      {
        final TrainQuery q = query(legs.get(i));
        if (q == null)
          continue;
        keys.put(i, q.mKey);
        if (!session.mQueries.containsKey(q.mKey))
        {
          session.mQueries.put(q.mKey, q);
          session.mQueue.add(q);
        }
      }
      if (!keys.isEmpty())
        session.mItineraries.put(itinerary, keys);
    }
    if (session.mItineraries.isEmpty())
      return NOTHING;
    // Known trains first, without a request.
    for (TrainQuery q : new ArrayList<>(session.mQueue))
    {
      final CacheEntry cached = cached(q.mKey);
      if (cached != null)
      {
        session.mQueue.remove(q);
        session.mResults.put(q.mKey, (DbData.Trip) cached.mValue);
        session.mDone.add(q.mKey);
      }
    }
    session.deliverReady();
    session.pump();
    return session;
  }

  private final class Session implements Cancellable
  {
    @NonNull
    final ItineraryListener mListener;
    final Map<String, TrainQuery> mQueries = new HashMap<>();
    final ArrayDeque<TrainQuery> mQueue = new ArrayDeque<>();
    // Itinerary -> leg index -> train key, in the given order.
    final LinkedHashMap<TransitItinerary, Map<Integer, String>> mItineraries = new LinkedHashMap<>();
    final Map<String, DbData.Trip> mResults = new HashMap<>();
    final Set<String> mDone = new HashSet<>();
    final Map<String, DbOverlayApi.Call<DbData.Trip>> mRunning = new HashMap<>();
    boolean mCancelled;

    Session(@NonNull ItineraryListener listener)
    {
      mListener = listener;
    }

    void pump()
    {
      while (!mCancelled && mRunning.size() < MAX_CONCURRENT && !mQueue.isEmpty())
      {
        if (isPaused())
        {
          // Give up on the rest; the feed's data stays.
          for (TrainQuery q : mQueue)
            mDone.add(q.mKey);
          mQueue.clear();
          deliverReady();
          return;
        }
        final TrainQuery q = mQueue.poll();
        ++mRequests;
        final DbOverlayApi.Call<DbData.Trip> call = mApi.trip(q.mNumber, q.mCategory, q.mDate, q.mTime, q.mStop);
        mRunning.put(q.mKey, call);
        call.result()
            .onSuccess(trip -> {
              put(q.mKey, trip);
              finish(q, trip);
            })
            .onFailure(error -> {
              if (error instanceof DbOverlayException
                  && ((DbOverlayException) error).getKind() == DbOverlayException.Kind.NOT_FOUND)
                put(q.mKey, null);
              onFailure(error);
              finish(q, null);
            });
      }
    }

    void finish(@NonNull TrainQuery q, @Nullable DbData.Trip trip)
    {
      mRunning.remove(q.mKey);
      if (mCancelled)
        return;
      mResults.put(q.mKey, trip);
      mDone.add(q.mKey);
      deliverReady();
      pump();
    }

    /** Reports the connections whose trains are all answered. */
    void deliverReady()
    {
      final List<TransitItinerary> ready = new ArrayList<>();
      for (Map.Entry<TransitItinerary, Map<Integer, String>> e : mItineraries.entrySet())
        if (mDone.containsAll(e.getValue().values()))
          ready.add(e.getKey());
      for (TransitItinerary itinerary : ready)
      {
        final Map<Integer, String> keys = mItineraries.remove(itinerary);
        final Map<Integer, DbData.Trip> trips = new HashMap<>();
        for (Map.Entry<Integer, String> k : keys.entrySet())
        {
          final DbData.Trip trip = mResults.get(k.getValue());
          if (trip != null)
            trips.put(k.getKey(), trip);
        }
        if (trips.isEmpty() || mCancelled)
          continue;
        final TransitItinerary overlaid = DbOverlay.apply(itinerary, trips);
        if (overlaid != itinerary)
          mListener.onOverlaid(itinerary, overlaid);
      }
    }

    @Override
    public void cancel()
    {
      mCancelled = true;
      mQueue.clear();
      for (DbOverlayApi.Call<DbData.Trip> call : mRunning.values())
        call.cancel();
      mRunning.clear();
    }
  }

  private void onFailure(@NonNull Throwable error)
  {
    if (!(error instanceof DbOverlayException))
      return;
    final DbOverlayException e = (DbOverlayException) error;
    switch (e.getKind())
    {
    case UNAVAILABLE:
    case RATE_LIMITED:
      pause(e.getRetryAfterSeconds() > 0 ? Math.min(e.getRetryAfterSeconds(), 12 * 3600) : PAUSE_SECONDS);
      break;
    case UNAUTHORIZED: pause(PAUSE_SECONDS); break;
    default: break;
    }
  }

  private void pause(long seconds)
  {
    final Instant until = mClock.now().plusSeconds(seconds);
    if (until.isAfter(mPausedUntil))
      mPausedUntil = until;
  }

  @Nullable
  private CacheEntry cached(@NonNull String key)
  {
    final CacheEntry e = mCache.get(key);
    if (e == null)
      return null;
    if (!mClock.now().isBefore(e.mExpires))
    {
      mCache.remove(key);
      return null;
    }
    return e;
  }

  private void put(@NonNull String key, @Nullable Object value)
  {
    mCache.put(key, new CacheEntry(value, mClock.now().plusSeconds(CACHE_SECONDS)));
    while (mCache.size() > MAX_CACHE_ENTRIES)
      mCache.remove(mCache.keySet().iterator().next());
  }
}
