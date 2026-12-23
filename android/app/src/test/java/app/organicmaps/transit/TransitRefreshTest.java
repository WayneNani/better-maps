package app.organicmaps.transit;

import static app.organicmaps.sdk.transit.TransitTestData.itinerary;
import static app.organicmaps.sdk.transit.TransitTestData.leg;
import static app.organicmaps.sdk.transit.TransitTestData.place;
import static app.organicmaps.sdk.transit.TransitTestData.plan;
import static app.organicmaps.sdk.transit.TransitTestData.t;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import androidx.annotation.NonNull;
import app.organicmaps.sdk.transit.TransitItinerary;
import app.organicmaps.sdk.transit.TransitLocation;
import app.organicmaps.sdk.transit.TransitMode;
import app.organicmaps.sdk.transit.TransitRoutingOptions;
import app.organicmaps.sdk.transit.TransitServiceException;
import app.organicmaps.sdk.transit.provider.TransitProviderRegistry;
import app.organicmaps.sdk.util.concurrency.Debouncer;
import java.io.File;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Refreshing the shown connections: by the user, and regularly for "depart now". */
public class TransitRefreshTest
{
  private static final TransitLocation HBF = TransitLocation.fromCoordinates(52.525, 13.3694);
  private static final TransitLocation ALEX = TransitLocation.fromCoordinates(52.5219, 13.4132);
  // 17:00 in Berlin.
  private static final Instant START = t("2026-10-25T16:00:00Z");

  private final FakeTransitProvider mProvider = new FakeTransitProvider();
  private final ManualScheduler mScheduler = new ManualScheduler();
  private final List<ConnectionsState> mRendered = new ArrayList<>();
  private final List<String> mDisplay = new ArrayList<>();
  private Instant mNow = START;
  private TransitConnectionsPresenter mPresenter;

  @Rule
  public final TemporaryFolder mFolder = new TemporaryFolder();

  @Before
  public void setUp()
  {
    final TransitProviderRegistry registry =
        new TransitProviderRegistry(Runnable::run, () -> mNow.toEpochMilli(), () -> true);
    registry.register(mProvider, TransitProviderRegistry.PRIORITY_DEFAULT);
    mPresenter = new TransitConnectionsPresenter(
        registry, TransitRoutingOptions::defaults, new TransitItemFactory(Fixtures.formatter()),
        new Debouncer(mScheduler, TransitConnectionsPresenter.DEBOUNCE_MS),
        ()
            -> mNow,
        new TransitConnectionsPresenter.RouteDisplay() {
          @Override
          public void show(@NonNull TransitItinerary itinerary)
          {
            mDisplay.add("show");
          }

          @Override
          public void clear()
          {
            mDisplay.add("clear");
          }
        },
        ()
            -> ConnectionsState.ViewMode.LIST,
        new SavedConnectionsStore(new File(mFolder.getRoot(), "saved.json"), Runnable::run, Runnable::run, () -> mNow));
    mPresenter.attach(mRendered::add);
  }

  /** A bus every |minute| after 17:00 with a delay; the server's id changes with every answer. */
  @NonNull
  private static TransitItinerary bus(int minute, int delayMinutes)
  {
    final Instant scheduled = START.plusSeconds(minute * 60L);
    final Instant departure = scheduled.plusSeconds(delayMinutes * 60L);
    return itinerary("id-" + minute + "-" + delayMinutes,
                     leg(TransitMode.BUS)
                         .from(place("Hbf").stop("hbf").departure(departure, scheduled).build())
                         .to(place("Alex").stop("alex").build())
                         .times(scheduled, scheduled.plusSeconds(600))
                         .delay(delayMinutes * 60, delayMinutes * 60)
                         .line("100", null, null)
                         .build());
  }

  private ConnectionsState state()
  {
    return mRendered.get(mRendered.size() - 1);
  }

  /** "17:05 +2" for each connection. */
  private String times()
  {
    final List<String> result = new ArrayList<>();
    for (ItineraryItem item : state().getItems())
      result.add((item.getDeparture() + " " + item.getDepartureDelay().getText()).trim());
    return String.join(", ", result);
  }

  private int requests()
  {
    return mProvider.mPlanRequests.size();
  }

  private void advance(long seconds)
  {
    mNow = mNow.plusSeconds(seconds);
  }

  private void search(@NonNull TransitItinerary... itineraries)
  {
    mPresenter.search(HBF, ALEX);
    mScheduler.advance(TransitConnectionsPresenter.DEBOUNCE_MS);
    mProvider.lastPlan().complete(plan("prev", "next", itineraries));
  }

  private void failOffline()
  {
    mProvider.lastPlan().fail(new TransitServiceException(TransitServiceException.Kind.NETWORK, 0, null, "off", null));
  }

  @Test
  public void departNowRefreshesItselfInPlace()
  {
    search(bus(5, 0), bus(15, 0), bus(25, 0));
    assertEquals("17:00", state().getUpdatedAt());
    assertFalse(state().isOutdated());

    advance(TransitConnectionsPresenter.AUTO_REFRESH_SECONDS - 1);
    mPresenter.onTick(false);
    assertEquals(1, requests());
    advance(1);
    mPresenter.onTick(false);
    assertEquals(2, requests());
    assertNull(mProvider.lastRequest().getTime());
    assertNull(mProvider.lastRequest().getPageCursor());
    // The connections stay while the answer is on its way, and it is asked for once.
    assertEquals("17:05, 17:15, 17:25", times());
    assertTrue(state().isRefreshing());
    assertFalse(state().isLoading());
    mPresenter.onTick(false);
    assertEquals(2, requests());

    final String key = state().getItems().get(1).getRidesKey();
    mProvider.lastPlan().complete(plan("prev2", "next2", bus(5, 0), bus(15, 3), bus(25, 0), bus(35, 0)));
    assertEquals("17:05, 17:18 +3, 17:25, 17:35", times());
    // The same row with another delay, although the server's id is another one.
    assertEquals(key, state().getItems().get(1).getRidesKey());
    assertEquals("17:01", state().getUpdatedAt());
    assertFalse(state().isRefreshing());
  }

  @Test
  public void departedConnectionsLeaveTheListOfNow()
  {
    search(bus(5, 0), bus(15, 0), bus(25, 0));
    mPresenter.setListener(null);
    advance(6 * 60);
    // Offline: also without an answer.
    mPresenter.onTick(false);
    assertEquals("17:15, 17:25", times());
    failOffline();
    assertEquals("17:15, 17:25", times());
    // Never an empty list: that would look like "no connections".
    advance(60 * 60);
    mPresenter.onTick(false);
    assertEquals("17:15, 17:25", times());
  }

  @Test
  public void aConnectionTheServerDoesNotKnowAnyMoreIsRemovedLaterPagesStay()
  {
    search(bus(5, 0), bus(15, 0), bus(25, 0));
    mPresenter.loadLater();
    mProvider.lastPlan().complete(plan(null, "next-later", bus(35, 0), bus(45, 0)));
    advance(100);
    mPresenter.onTick(false);
    mProvider.lastPlan().complete(plan("p", "n", bus(5, 1), bus(25, 0)));
    assertEquals("17:06 +1, 17:25, 17:35, 17:45", times());
    // Paging goes on after the last page.
    mPresenter.loadLater();
    assertEquals("next-later", mProvider.lastRequest().getPageCursor());
  }

  @Test
  public void earlierConnectionsAskedForStay()
  {
    search(bus(5, 0), bus(15, 0));
    mPresenter.loadEarlier();
    mProvider.lastPlan().complete(plan("prev-earlier", null, bus(-15, 0), bus(-5, 0)));
    assertEquals("16:45, 16:55, 17:05, 17:15", times());
    advance(100);
    mPresenter.onTick(false);
    assertEquals("16:45, 16:55, 17:05, 17:15", times());
    mProvider.lastPlan().complete(plan("p", "n", bus(5, 0), bus(15, 0), bus(25, 0)));
    assertEquals("16:45, 16:55, 17:05, 17:15, 17:25", times());
    mPresenter.loadEarlier();
    assertEquals("prev-earlier", mProvider.lastRequest().getPageCursor());
  }

  @Test
  public void openConnectionStaysOpenWithNewDelays()
  {
    search(bus(5, 0), bus(15, 0), bus(25, 0));
    mPresenter.select(1);
    mDisplay.clear();
    // The first bus is gone: the open connection moves up.
    advance(6 * 60);
    mPresenter.onTick(false);
    mProvider.lastPlan().complete(plan("p", "n", bus(15, 4), bus(25, 0)));
    assertEquals(ConnectionsState.Screen.DETAIL, state().getScreen());
    assertEquals("17:19", state().getSelected().getDeparture());
    assertEquals("17:19", state().getLegs().get(0).getDeparture());
    // The map is not drawn (and moved) again.
    assertTrue(mDisplay.isEmpty());

    // It stays even if the server does not offer it any more, or it has departed.
    advance(30 * 60);
    mPresenter.onTick(false);
    mProvider.lastPlan().complete(plan("p", "n", bus(45, 0)));
    assertEquals("17:19", state().getSelected().getDeparture());
    mPresenter.back();
    advance(10);
    mPresenter.onTick(false);
    assertEquals("17:45", times());
  }

  @Test
  public void failedRefreshKeepsTheListSaysSoAndTriesLessOften()
  {
    search(bus(50, 0));
    advance(90);
    mPresenter.onTick(false);
    failOffline();
    assertEquals("17:50", times());
    assertNull(state().getError());
    assertEquals(TransitError.NETWORK, state().getRefreshError());
    assertTrue(state().isOutdated());
    assertEquals("17:00", state().getUpdatedAt());

    advance(90);
    mPresenter.onTick(false);
    assertEquals(2, requests());
    advance(90);
    mPresenter.onTick(false);
    assertEquals(3, requests());
    mProvider.lastPlan().complete(plan("p", "n", bus(50, 1)));
    assertNull(state().getRefreshError());
    assertFalse(state().isOutdated());
  }

  @Test
  public void nothingHappensWhileTheUserIsBusy()
  {
    search(bus(1, 0), bus(15, 0));
    advance(200);
    final int rendered = mRendered.size();
    mPresenter.onTick(true);
    assertEquals(1, requests());
    assertEquals(rendered, mRendered.size());

    // Other departures of a ride are open.
    mPresenter.toggleAlternatives(1, 0);
    final int before = requests();
    mPresenter.onTick(false);
    assertEquals(before, requests());
    assertEquals(2, state().getItems().size());
  }

  @Test
  public void answerDuringOpenAlternativesIsDropped()
  {
    search(bus(5, 0), bus(15, 0));
    advance(90);
    mPresenter.onTick(false);
    final int refresh = mProvider.mPlanResults.size() - 1;
    mPresenter.toggleAlternatives(1, 0);
    mProvider.mPlanResults.get(refresh).complete(plan("p", "n", bus(15, 9)));
    assertEquals("17:05, 17:15", times());
    assertFalse(state().isRefreshing());
    assertTrue(state().getAlternatives() != null);
  }

  @Test
  public void chosenTimeIsRefreshedByTheUserOnly()
  {
    mPresenter.setTime(START.plusSeconds(3600), false);
    search(bus(65, 0));
    advance(600);
    mPresenter.onTick(false);
    assertEquals(1, requests());
    assertTrue(state().isOutdated());

    mPresenter.refresh();
    assertEquals(2, requests());
    assertEquals(START.plusSeconds(3600), mProvider.lastRequest().getTime());
    mProvider.lastPlan().complete(plan("p", "n", bus(65, 2)));
    assertEquals("18:07 +2", times());
    // Again right away: nothing newer to expect.
    mPresenter.refresh();
    assertEquals(2, requests());
  }

  @Test
  public void refreshAfterAFailedSearchIsARetry()
  {
    mPresenter.search(HBF, ALEX);
    mScheduler.advance(TransitConnectionsPresenter.DEBOUNCE_MS);
    failOffline();
    assertNull(state().getUpdatedAt());
    mPresenter.onTick(false);
    assertEquals(1, requests());
    mPresenter.refresh();
    assertTrue(state().isLoading());
    assertEquals(2, requests());
  }

  @Test
  public void answerForAnOldSearchIsDropped()
  {
    search(bus(5, 0));
    advance(90);
    mPresenter.onTick(false);
    final int refresh = mProvider.mPlanResults.size() - 1;
    mPresenter.search(ALEX, HBF);
    mProvider.mPlanResults.get(refresh).complete(plan("p", "n", bus(5, 9)));
    assertTrue(state().getItems().isEmpty());
    assertTrue(state().isLoading());
  }

  @Test
  public void listAfterHoursIsReplaced()
  {
    search(bus(5, 0), bus(15, 0));
    mPresenter.loadLater();
    mProvider.lastPlan().complete(plan(null, "next-later", bus(35, 0)));
    advance(5 * 3600);
    mPresenter.onTick(false);
    mProvider.lastPlan().complete(plan("p", "n", bus(305, 0), bus(315, 0)));
    assertEquals("22:05, 22:15", times());
    mPresenter.loadLater();
    assertEquals("n", mProvider.lastRequest().getPageCursor());
  }

  @Test
  public void shiftOfAList()
  {
    assertEquals(Integer.valueOf(-1), ConnectionsMerge.shift(List.of("a", "b", "c"), List.of("b", "c", "d")));
    assertEquals(Integer.valueOf(2), ConnectionsMerge.shift(List.of("a", "b"), List.of("x", "y", "a", "b")));
    assertEquals(Integer.valueOf(0), ConnectionsMerge.shift(List.of("a", "b"), List.of("a", "x", "b")));
    assertNull(ConnectionsMerge.shift(List.of("a"), List.of("b")));
    assertNull(ConnectionsMerge.shift(List.of(), List.of("b")));
  }
}
