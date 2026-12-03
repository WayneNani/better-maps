package app.organicmaps.sdk.transit.db;

import static app.organicmaps.sdk.transit.TransitTestData.departure;
import static app.organicmaps.sdk.transit.TransitTestData.departures;
import static app.organicmaps.sdk.transit.TransitTestData.itinerary;
import static app.organicmaps.sdk.transit.TransitTestData.leg;
import static app.organicmaps.sdk.transit.TransitTestData.place;
import static app.organicmaps.sdk.transit.TransitTestData.train;
import static app.organicmaps.sdk.transit.db.DbFixtures.SIEGBURG;
import static app.organicmaps.sdk.transit.db.DbFixtures.TRIP_ID;
import static app.organicmaps.sdk.transit.db.DbFixtures.at;
import static app.organicmaps.sdk.transit.db.DbFixtures.feedPlace;
import static app.organicmaps.sdk.transit.db.DbFixtures.feedRide;
import static app.organicmaps.sdk.transit.db.DbFixtures.trip523;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.sdk.transit.TransitDepartures;
import app.organicmaps.sdk.transit.TransitItinerary;
import app.organicmaps.sdk.transit.TransitLeg;
import app.organicmaps.sdk.transit.TransitMode;
import app.organicmaps.sdk.util.concurrency.AsyncResult;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executor;
import org.junit.Before;
import org.junit.Test;

public class DbOverlayServiceTest
{
  private static final Executor DIRECT = Runnable::run;

  /** Records the requests; the test completes them. */
  private static final class FakeApi implements DbOverlayApi
  {
    static final class Pending<T> implements Call<T>
    {
      final AsyncResult<T> mResult = new AsyncResult<>(DIRECT);
      final String mWhat;
      boolean mCancelled;

      Pending(String what)
      {
        mWhat = what;
      }

      @NonNull
      @Override
      public AsyncResult<T> result()
      {
        return mResult;
      }

      @Override
      public void cancel()
      {
        mCancelled = true;
      }
    }

    final List<Pending<DbData.Trip>> trips = new ArrayList<>();
    final List<Pending<DbData.Departures>> boards = new ArrayList<>();

    @NonNull
    @Override
    public Call<DbData.Departures> departures(@NonNull StopQuery stop, @NonNull Instant when, int minutes)
    {
      final Pending<DbData.Departures> p = new Pending<>(stop.name + "@" + when);
      boards.add(p);
      return p;
    }

    @NonNull
    @Override
    public Call<DbData.Trip> trip(@NonNull String number, @Nullable String category, @Nullable String date,
                                  @NonNull Instant time, @NonNull StopQuery stop)
    {
      final Pending<DbData.Trip> p = new Pending<>(category + " " + number + " " + date + " " + stop.name + " " + time);
      trips.add(p);
      return p;
    }

    int running()
    {
      int n = 0;
      for (Pending<DbData.Trip> p : trips)
        if (!p.mResult.isDone() && !p.mCancelled)
          ++n;
      return n;
    }
  }

  private FakeApi mApi;
  private Instant mNow;
  private DbOverlayService mService;
  private final List<TransitItinerary[]> mDelivered = new ArrayList<>();

  @Before
  public void setUp()
  {
    mApi = new FakeApi();
    mNow = at("05:00");
    mService = new DbOverlayService(mApi, () -> mNow);
  }

  private DbOverlayService.Cancellable overlay(TransitItinerary... itineraries)
  {
    return mService.itineraries(Arrays.asList(itineraries), (o, n) -> mDelivered.add(new TransitItinerary[] {o, n}));
  }

  @NonNull
  private static TransitItinerary withIce(@NonNull String id)
  {
    return itinerary(id, feedRide());
  }

  @NonNull
  private static TransitLeg dbRide(@NonNull String number, @NonNull String hhmm)
  {
    return leg(TransitMode.REGIONAL_RAIL)
        .from(feedPlace(SIEGBURG, null, hhmm, "3"))
        .to(place("Troisdorf").at(50.81, 7.15).arrival(at(hhmm).plusSeconds(600), at(hhmm).plusSeconds(600)).build())
        .times(at(hhmm), at(hhmm).plusSeconds(600))
        .line("RE9", null, null)
        .train("DB Regio AG NRW", number, "20261126_05:00_de-DELFI_" + number)
        .build();
  }

  @Test
  public void asksOnceForTheSameTrainInSeveralConnections()
  {
    overlay(withIce("a"), withIce("b"), withIce("c"));
    assertEquals(1, mApi.trips.size());
    assertEquals("ICE 523 2026-11-26 Köln Hbf " + at("05:15"), mApi.trips.get(0).mWhat);
    mApi.trips.get(0).mResult.complete(trip523(0));
    assertEquals(3, mDelivered.size());
    assertEquals("a", mDelivered.get(0)[1].getId());
    assertEquals(DbOverlay.SOURCE, mDelivered.get(0)[1].getLegs().get(0).getRealtimeSource());
  }

  @Test
  public void cachesAnswersForAMinute()
  {
    overlay(withIce("a"));
    mApi.trips.get(0).mResult.complete(trip523(0));
    overlay(withIce("b"));
    assertEquals(1, mApi.trips.size());
    assertEquals(2, mDelivered.size());
    mNow = mNow.plusSeconds(DbOverlayService.CACHE_SECONDS);
    overlay(withIce("c"));
    assertEquals(2, mApi.trips.size());
  }

  @Test
  public void notFoundIsCachedAndSilent()
  {
    overlay(withIce("a"));
    mApi.trips.get(0).mResult.fail(new DbOverlayException(DbOverlayException.Kind.NOT_FOUND, 404, 0, "HTTP 404", null));
    assertTrue(mDelivered.isEmpty());
    overlay(withIce("b"));
    assertEquals(1, mApi.trips.size());
  }

  @Test
  public void atMostThreeRequestsAtATime()
  {
    final List<TransitItinerary> list = new ArrayList<>();
    for (int i = 0; i < 6; ++i)
      list.add(itinerary("c" + i, dbRide(String.valueOf(10500 + i), "05:3" + i)));
    mService.itineraries(list, (o, n) -> mDelivered.add(new TransitItinerary[] {o, n}));
    assertEquals(DbOverlayService.MAX_CONCURRENT, mApi.trips.size());
    mApi.trips.get(0).mResult.fail(new DbOverlayException(DbOverlayException.Kind.FAILED, 0, 0, "net", null));
    assertEquals(4, mApi.trips.size());
    assertEquals(3, mApi.running());
  }

  @Test
  public void unavailablePausesAllRequests()
  {
    overlay(withIce("a"), itinerary("b", dbRide("10501", "05:40")), itinerary("c", dbRide("10502", "05:50")),
            itinerary("d", dbRide("10503", "06:00")));
    assertEquals(3, mApi.trips.size());
    mApi.trips.get(0).mResult.fail(new DbOverlayException(DbOverlayException.Kind.UNAVAILABLE, 503, 3600, "HTTP 503", null));
    // The fourth train is not asked for any more.
    assertEquals(3, mApi.trips.size());
    assertTrue(mService.isPaused());
    overlay(itinerary("e", dbRide("10509", "06:10")));
    assertEquals(3, mApi.trips.size());
    mNow = mNow.plusSeconds(3600);
    assertFalse(mService.isPaused());
    overlay(itinerary("f", dbRide("10509", "06:10")));
    assertEquals(4, mApi.trips.size());
  }

  @Test
  public void cancelStopsRequestsAndDeliveries()
  {
    final DbOverlayService.Cancellable call = overlay(withIce("a"));
    call.cancel();
    assertTrue(mApi.trips.get(0).mCancelled);
    mApi.trips.get(0).mResult.complete(trip523(0));
    assertTrue(mDelivered.isEmpty());
  }

  @Test
  public void connectionsWithoutDbTrainsSendNothing()
  {
    final TransitLeg tram = leg(TransitMode.TRAM).from(place("A").build()).to(place("B").build())
                                .times(at("05:00"), at("05:10")).line("66", null, null).build();
    overlay(itinerary("x", tram));
    assertEquals(0, mApi.trips.size());
  }

  @Test
  public void connectionReportedWhenAllItsTrainsAreKnown()
  {
    final TransitLeg ice = feedRide();
    final TransitLeg re = dbRide("10510", "06:10");
    overlay(itinerary("two", ice, re));
    assertEquals(2, mApi.trips.size());
    mApi.trips.get(0).mResult.complete(trip523(0));
    assertTrue(mDelivered.isEmpty());
    mApi.trips.get(1).mResult.fail(new DbOverlayException(DbOverlayException.Kind.NOT_FOUND, 404, 0, "x", null));
    assertEquals(1, mDelivered.size());
    assertEquals(DbOverlay.SOURCE, mDelivered.get(0)[1].getLegs().get(0).getRealtimeSource());
    assertNull(mDelivered.get(0)[1].getLegs().get(1).getRealtimeSource());
  }

  @Test
  public void departuresOnlyWithDbTrains()
  {
    final List<TransitDepartures> delivered = new ArrayList<>();
    final TransitDepartures tramOnly = departures("Siegburg/Bonn",
        departure(TransitMode.TRAM, "66", "Bonn", place("Siegburg/Bonn").departure(at("05:40"), at("05:40")).build(), false, false, null));
    mService.departures(tramOnly, delivered::add);
    assertEquals(0, mApi.boards.size());

    final TransitDepartures withIce = departures("Siegburg/Bonn", train(
        departure(TransitMode.HIGHSPEED_RAIL, "ICE 523", "Nürnberg Hbf",
                  place("Siegburg/Bonn").at(50.7936, 7.2034).departure(at("05:45"), at("05:45")).track("1", "1").build(), false, false, null),
        "DB Fernverkehr AG", "523", TRIP_ID));
    mService.departures(withIce, delivered::add);
    assertEquals(1, mApi.boards.size());
    // The board starts 10 min before the first DB train.
    assertEquals("Siegburg/Bonn@" + at("05:35"), mApi.boards.get(0).mWhat);
    mApi.boards.get(0).mResult.complete(new DbData.Departures(SIEGBURG, Collections.singletonList(
        DbFixtures.dbDeparture("523", "2026-11-26", at("06:00"), at("06:02"), "1", "2", false))));
    assertEquals(1, delivered.size());
    assertEquals(at("06:02"), delivered.get(0).getDepartures().get(0).getDeparture());
    // Cached: the same board again without a request.
    mService.departures(withIce, delivered::add);
    assertEquals(1, mApi.boards.size());
    assertEquals(2, delivered.size());
  }
}
