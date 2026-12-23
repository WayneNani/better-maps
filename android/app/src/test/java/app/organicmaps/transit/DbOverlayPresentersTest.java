package app.organicmaps.transit;

import static app.organicmaps.sdk.transit.TransitTestData.departure;
import static app.organicmaps.sdk.transit.TransitTestData.departures;
import static app.organicmaps.sdk.transit.TransitTestData.itinerary;
import static app.organicmaps.sdk.transit.TransitTestData.leg;
import static app.organicmaps.sdk.transit.TransitTestData.place;
import static app.organicmaps.sdk.transit.TransitTestData.plan;
import static app.organicmaps.sdk.transit.TransitTestData.train;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.sdk.transit.TransitDepartures;
import app.organicmaps.sdk.transit.TransitItinerary;
import app.organicmaps.sdk.transit.TransitLeg;
import app.organicmaps.sdk.transit.TransitLocation;
import app.organicmaps.sdk.transit.TransitMode;
import app.organicmaps.sdk.transit.TransitPlace;
import app.organicmaps.sdk.transit.TransitRoutingOptions;
import app.organicmaps.sdk.transit.db.DbData;
import app.organicmaps.sdk.transit.db.DbOverlayApi;
import app.organicmaps.sdk.transit.db.DbOverlayException;
import app.organicmaps.sdk.transit.db.DbOverlayService;
import app.organicmaps.sdk.transit.provider.TransitProviderRegistry;
import app.organicmaps.sdk.util.concurrency.AsyncResult;
import app.organicmaps.sdk.util.concurrency.Debouncer;
import java.io.File;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * The DB overlay in the departure board and the connection list: ICE 523 on 2026-11-26, 05:45 at Siegburg/Bonn in
 * Transitous, 06:00 (+2, platform 2) at DB.
 */
public class DbOverlayPresentersTest
{
  private static final double SIEGBURG_LAT = 50.7940;
  private static final double SIEGBURG_LON = 7.2026;

  /** The DB server; the test completes its answers. */
  private static final class FakeDb implements DbOverlayApi
  {
    final List<AsyncResult<DbData.Departures>> boards = new ArrayList<>();
    final List<AsyncResult<DbData.Trip>> trips = new ArrayList<>();
    final List<String> cancelled = new ArrayList<>();

    @NonNull
    @Override
    public Call<DbData.Departures> departures(@NonNull StopQuery stop, @NonNull Instant when, int minutes)
    {
      final AsyncResult<DbData.Departures> r = new AsyncResult<>(Runnable::run);
      boards.add(r);
      return call(r, "board");
    }

    @NonNull
    @Override
    public Call<DbData.Trip> trip(@NonNull String number, @Nullable String category, @Nullable String date,
                                  @NonNull Instant time, @NonNull StopQuery stop)
    {
      final AsyncResult<DbData.Trip> r = new AsyncResult<>(Runnable::run);
      trips.add(r);
      return call(r, "trip " + number);
    }

    @NonNull
    private <T> Call<T> call(@NonNull AsyncResult<T> r, @NonNull String what)
    {
      return new Call<T>() {
        @NonNull
        @Override
        public AsyncResult<T> result()
        {
          return r;
        }

        @Override
        public void cancel()
        {
          cancelled.add(what);
        }
      };
    }
  }

  @Rule
  public final TemporaryFolder mFolder = new TemporaryFolder();

  private final FakeTransitProvider mProvider = new FakeTransitProvider();
  private final FakeDb mDb = new FakeDb();
  private final ManualScheduler mScheduler = new ManualScheduler();
  private DbOverlayService mService;
  private boolean mDbOn = true;

  @NonNull
  private static Instant at(@NonNull String hhmm)
  {
    return LocalDateTime.parse("2026-11-26T" + hhmm).atZone(Fixtures.BERLIN).toInstant();
  }

  @Before
  public void setUp()
  {
    mService = new DbOverlayService(mDb, () -> at("05:00"));
  }

  @NonNull
  private TransitProviderRegistry registry()
  {
    final TransitProviderRegistry registry = new TransitProviderRegistry(Runnable::run, () -> 0L, () -> true);
    registry.register(mProvider, TransitProviderRegistry.PRIORITY_DEFAULT);
    return registry;
  }

  @NonNull
  private DbOverlaySource source()
  {
    return () -> mDbOn ? mService : null;
  }

  @NonNull
  private static DbData.Station siegburgDb()
  {
    return new DbData.Station("8005556", "Siegburg/Bonn", 50.794052, 7.202616);
  }

  @NonNull
  private static TransitDepartures siegburgFeed()
  {
    final TransitPlace place = place("Siegburg/Bonn").at(SIEGBURG_LAT, SIEGBURG_LON).departure(at("05:45"), at("05:45")).track("1", "1").build();
    return departures("Siegburg/Bonn",
                      train(departure(TransitMode.HIGHSPEED_RAIL, "ICE 523", "Nürnberg Hbf", place, false, false, "ffffff"),
                            "DB Fernverkehr AG", "523", "20261126_03:47_de-DELFI_3490175978"));
  }

  @NonNull
  private static DbData.Departures siegburgDb523()
  {
    return new DbData.Departures(siegburgDb(), Collections.singletonList(new DbData.Departure(
        "2|#VN#1#ZE#523#", "ICE 523", "ICE", "523", "2026-11-26", siegburgDb(), at("06:00"), at("06:02"), "1", "2",
        false, Collections.emptyList())));
  }

  private TransitDeparturesPresenter departuresPresenter(@NonNull List<DeparturesState> rendered)
  {
    final TransitDeparturesPresenter p =
        new TransitDeparturesPresenter(registry(), () -> TransitConsent.State.GRANTED,
                                       new TransitItemFactory(Fixtures.formatter()), () -> at("05:30"), source());
    p.attach(rendered::add);
    return p;
  }

  @Test
  public void departureBoardShowsDbTimesAfterTransitous()
  {
    final List<DeparturesState> rendered = new ArrayList<>();
    final TransitDeparturesPresenter p = departuresPresenter(rendered);
    p.load(SIEGBURG_LAT, SIEGBURG_LON);
    mProvider.mDepartureResults.get(0).complete(siegburgFeed());

    // Transitous first, without waiting for DB.
    DeparturesState state = rendered.get(rendered.size() - 1);
    assertEquals("05:45", state.getItems().get(0).getTime());
    assertNull(state.getItems().get(0).getSource());
    assertFalse(state.isDbUsed());
    assertEquals(1, mDb.boards.size());

    mDb.boards.get(0).complete(siegburgDb523());
    state = rendered.get(rendered.size() - 1);
    final DepartureItem ice = state.getItems().get(0);
    assertTrue(state.isDbUsed());
    assertEquals("06:02", ice.getTime());
    assertEquals("+2", ice.getDelay().getText());
    assertEquals("DB", ice.getSource());
    assertEquals("Timetable changed: 06:00 instead of 05:45", ice.getNote());
    assertEquals("Pl. 2", ice.getTrack());
    assertTrue(ice.isTrackChanged());
  }

  @Test
  public void departureBoardKeepsTransitousOnDbFailure()
  {
    final List<DeparturesState> rendered = new ArrayList<>();
    final TransitDeparturesPresenter p = departuresPresenter(rendered);
    p.load(SIEGBURG_LAT, SIEGBURG_LON);
    mProvider.mDepartureResults.get(0).complete(siegburgFeed());
    final int count = rendered.size();
    mDb.boards.get(0).fail(new DbOverlayException(DbOverlayException.Kind.UNAVAILABLE, 503, 3600, "HTTP 503", null));
    assertEquals(count, rendered.size());
    assertEquals("05:45", rendered.get(count - 1).getItems().get(0).getTime());
    assertEquals(DeparturesState.Status.CONTENT, rendered.get(count - 1).getStatus());
  }

  @Test
  public void departureBoardDropsDbAnswerOfAnotherPlace()
  {
    final List<DeparturesState> rendered = new ArrayList<>();
    final TransitDeparturesPresenter p = departuresPresenter(rendered);
    p.load(SIEGBURG_LAT, SIEGBURG_LON);
    mProvider.mDepartureResults.get(0).complete(siegburgFeed());
    p.clear();
    assertEquals(Collections.singletonList("board"), mDb.cancelled);
    final int count = rendered.size();
    mDb.boards.get(0).complete(siegburgDb523());
    assertEquals(count, rendered.size());
  }

  @Test
  public void departureBoardWithoutDbSetting()
  {
    mDbOn = false;
    final List<DeparturesState> rendered = new ArrayList<>();
    final TransitDeparturesPresenter p = departuresPresenter(rendered);
    p.load(SIEGBURG_LAT, SIEGBURG_LON);
    mProvider.mDepartureResults.get(0).complete(siegburgFeed());
    assertTrue(mDb.boards.isEmpty());
  }

  // --- Connections -----------------------------------------------------------------------------------------------

  @NonNull
  private static TransitPlace stop(@NonNull String name, double lat, double lon, @Nullable String arr,
                                   @Nullable String dep, @Nullable String track)
  {
    return place(name)
        .stop("de:" + name)
        .at(lat, lon)
        .arrival(arr != null ? at(arr) : null, arr != null ? at(arr) : null)
        .departure(dep != null ? at(dep) : null, dep != null ? at(dep) : null)
        .track(track, track)
        .build();
  }

  /** Köln Hbf 05:15 -> Siegburg/Bonn 05:43 with ICE 523, 3 min walk, S19 05:52 -> Hennef. */
  @NonNull
  private static TransitItinerary connection()
  {
    final TransitLeg ice = leg(TransitMode.HIGHSPEED_RAIL)
                               .from(stop("Köln Hbf", 50.9432, 6.9589, null, "05:15", "5"))
                               .to(stop("Siegburg/Bonn", SIEGBURG_LAT, SIEGBURG_LON, "05:43", null, "1"))
                               .times(at("05:15"), at("05:43"))
                               .line("ICE 523", "ffffff", "000000")
                               .train("DB Fernverkehr AG", "523", "20261126_03:47_de-DELFI_3490175978")
                               .build();
    final TransitLeg walk = leg(TransitMode.WALK)
                                .from(stop("Siegburg/Bonn", SIEGBURG_LAT, SIEGBURG_LON, null, null, null))
                                .to(stop("Siegburg/Bonn", SIEGBURG_LAT, SIEGBURG_LON, null, null, null))
                                .times(at("05:43"), at("05:46"))
                                .build();
    final TransitLeg s19 = leg(TransitMode.SUBURBAN)
                               .from(stop("Siegburg/Bonn", SIEGBURG_LAT, SIEGBURG_LON, null, "05:52", "4"))
                               .to(stop("Hennef(Sieg)", 50.776, 7.284, "06:00", null, "1"))
                               .times(at("05:52"), at("06:00"))
                               .line("S19", "000000", "ffffff")
                               .train("Regionalverkehr Köln", "32011", "20261126_05:10_de-DELFI_2")
                               .build();
    return itinerary("ice-s19", ice, walk, s19);
  }

  @NonNull
  private static DbData.Trip trip523()
  {
    final DbData.Station koeln = new DbData.Station("8000207", "Köln Hbf", 50.94282, 6.959197);
    return new DbData.Trip("2|#VN#1#ZE#523#", "ICE 523", "523", "DB Fernverkehr AG", "2026-11-26", false,
                           Collections.emptyList(),
                           Arrays.asList(new DbData.Stop(koeln, null, null, at("05:30"), at("05:32"), "5", null, false, false),
                                         new DbData.Stop(siegburgDb(), at("05:58"), at("06:00"), at("06:00"), at("06:02"), "1", "2", false, false)),
                           0);
  }

  @Test
  public void connectionGetsDbTimesAndTransferWarning()
  {
    final File file = new File(mFolder.getRoot(), "saved.json");
    final TransitConnectionsPresenter p = new TransitConnectionsPresenter(
        registry(), TransitRoutingOptions::defaults, new TransitItemFactory(Fixtures.formatter()),
        new Debouncer(mScheduler, TransitConnectionsPresenter.DEBOUNCE_MS), () -> at("05:00"),
        new TransitConnectionsPresenter.RouteDisplay() {
          @Override
          public void show(@NonNull TransitItinerary itinerary)
          {}

          @Override
          public void clear()
          {}
        }, () -> ConnectionsState.ViewMode.LIST, new SavedConnectionsStore(file, Runnable::run, Runnable::run, () -> at("05:00")));
    p.setDbOverlay(source());
    final List<ConnectionsState> rendered = new ArrayList<>();
    p.attach(rendered::add);
    p.search(TransitLocation.fromCoordinates(50.9432, 6.9589), TransitLocation.fromCoordinates(50.776, 7.284));
    mScheduler.advance(TransitConnectionsPresenter.DEBOUNCE_MS);
    mProvider.mPlanResults.get(0).complete(plan(null, null, connection()));

    ItineraryItem item = rendered.get(rendered.size() - 1).getItems().get(0);
    assertEquals("05:15", item.getDeparture());
    assertNull(item.getDbNote());
    // Only the DB train is asked for (S19 of another operator is not).
    assertEquals(1, mDb.trips.size());

    mDb.trips.get(0).complete(trip523());
    final ConnectionsState state = rendered.get(rendered.size() - 1);
    item = state.getItems().get(0);
    assertEquals("05:32", item.getDeparture());
    assertEquals("Connection missed (DB)", item.getDbNote());
    assertTrue(item.isDbWarning());

    p.select(0);
    final List<LegItem> legs = rendered.get(rendered.size() - 1).getLegs();
    final LegItem ice = legs.get(0);
    assertEquals("DB", ice.getSource());
    assertEquals("Timetable changed: 05:30 instead of 05:15", ice.getNote());
    assertEquals("06:00", ice.getArrival());
    assertEquals("Pl. 2", ice.getToTrack());
    final LegItem s19 = legs.get(legs.size() - 1);
    assertEquals("Connection missed (DB)", s19.getTransferWarning());
  }
}
