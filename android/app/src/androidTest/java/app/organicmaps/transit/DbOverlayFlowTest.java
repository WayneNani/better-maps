package app.organicmaps.transit;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.ViewMatchers.isDisplayed;
import static androidx.test.espresso.matcher.ViewMatchers.withText;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.SystemClock;
import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.testing.FragmentScenario;
import androidx.lifecycle.ViewModelProvider;
import androidx.recyclerview.widget.RecyclerView;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import app.organicmaps.R;
import app.organicmaps.sdk.bookmarks.data.FeatureId;
import app.organicmaps.sdk.bookmarks.data.MapObject;
import app.organicmaps.sdk.bookmarks.data.RoadWarningMarkType;
import app.organicmaps.sdk.search.Popularity;
import app.organicmaps.sdk.transit.OnlineTransitService;
import app.organicmaps.sdk.transit.TransitItinerary;
import app.organicmaps.sdk.transit.TransitLocation;
import app.organicmaps.sdk.transit.TransitServiceConfig;
import app.organicmaps.sdk.transit.db.DbOverlayClient;
import app.organicmaps.sdk.transit.db.DbOverlayService;
import app.organicmaps.sdk.transit.provider.TransitousProvider;
import app.organicmaps.widget.placepage.PlacePageViewModel;
import app.organicmaps.widget.placepage.sections.PlacePageTransitDeparturesFragment;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * DB realtime (unofficial) in the connection panel: Transitous (mock server, MOTIS answer with ICE 523 Köln ->
 * Siegburg/Bonn 05:15-05:43 and the S19 at 05:52) and the DB overlay server (mock, ICE 523 at DB 05:30-06:00, platform
 * 2, airport stop cancelled). The list first shows Transitous, then DB's times and "Connection missed according to
 * DB"; the details show the DB label, the timetable change and the missed transfer. Screenshots go to the app's
 * external files (dboverlay/), nothing leaves the device.
 */
@RunWith(AndroidJUnit4.class)
public class DbOverlayFlowTest
{
  private static final TransitLocation KOELN = TransitLocation.fromCoordinates(50.9446, 6.9566);
  private static final TransitLocation HENNEF = TransitLocation.fromCoordinates(50.7781, 7.2865);
  private static final long TIMEOUT_MS = 10_000;
  private static final String TOKEN = "test-token-not-a-secret-0123456789";

  private MockWebServer mTransitous;
  private MockWebServer mDb;
  private final List<String> mDbRequests = new ArrayList<>();
  private TransitServices mServices;
  private Context mContext;

  @Before
  public void setUp() throws Exception
  {
    mContext = InstrumentationRegistry.getInstrumentation().getTargetContext();
    final String plan = asset("plan_ice523_siegburg.json");
    final String geocode = asset("reverse_geocode_siegburg.json");
    final String stoptimes = asset("stoptimes_siegburg.json");
    mTransitous = new MockWebServer();
    mTransitous.setDispatcher(new Dispatcher() {
      @NonNull
      @Override
      public MockResponse dispatch(@NonNull RecordedRequest request)
      {
        final String path = request.getRequestUrl().encodedPath();
        final String body = path.contains("plan") ? plan : path.contains("reverse-geocode") ? geocode
                          : path.contains("stoptimes") ? stoptimes : null;
        if (body == null)
          return new MockResponse().setResponseCode(404);
        return new MockResponse().setHeader("Content-Type", "application/json").setBody(body);
      }
    });
    mTransitous.start();
    final String trip = asset("db_trip_ice523.json");
    final String departures = asset("db_departures_siegburg.json");
    mDb = new MockWebServer();
    mDb.setDispatcher(new Dispatcher() {
      @NonNull
      @Override
      public MockResponse dispatch(@NonNull RecordedRequest request)
      {
        synchronized (mDbRequests)
        {
          mDbRequests.add(request.getRequestUrl().encodedPath() + " " + request.getRequestUrl().queryParameter("number")
                          + " " + request.getHeader("Authorization"));
        }
        if ("523".equals(request.getRequestUrl().queryParameter("number")))
          return new MockResponse().setHeader("Content-Type", "application/json").setBody(trip);
        if (request.getRequestUrl().encodedPath().endsWith("/v1/departures"))
          return new MockResponse().setHeader("Content-Type", "application/json").setBody(departures);
        return new MockResponse().setResponseCode(404).setBody("{\"error\":\"not_found\"}");
      }
    });
    mDb.start();
    final String transitousUrl = mTransitous.url("/").toString();
    final String dbUrl = mDb.url("/db").toString();
    onMain(() -> {
      mServices = TransitServices.get(mContext);
      mServices.getConsent().grant(System.currentTimeMillis());
      mServices.setProviderForTesting(new TransitousProvider(
          new OnlineTransitService(TransitServiceConfig.builder("better-maps-test").setBaseUrl(transitousUrl).build(),
                                   ContextCompat.getMainExecutor(mContext))));
      final DbOverlayService db = new DbOverlayService(
          new DbOverlayClient(dbUrl, TOKEN, "better-maps-test", ContextCompat.getMainExecutor(mContext)), Instant::now);
      mServices.setDbOverlayForTesting(() -> db);
      mServices.setRouteDisplayForTesting(new TransitConnectionsPresenter.RouteDisplay() {
        @Override
        public void show(@NonNull TransitItinerary itinerary)
        {}

        @Override
        public void clear()
        {}
      });
      mServices.getConnectionsPresenter().clear();
      return null;
    });
  }

  @After
  public void tearDown() throws Exception
  {
    onMain(() -> {
      mServices.getConnectionsPresenter().clear();
      mServices.setDbOverlayForTesting(null);
      mServices.getConsent().reset();
      return null;
    });
    mTransitous.shutdown();
    mDb.shutdown();
  }

  @Test
  public void connectionShowsDbTimesAndMissedTransfer() throws Exception
  {
    final FragmentScenario<OnlineTransitFlowTest.PanelHostFragment> scenario = FragmentScenario.launchInContainer(
        OnlineTransitFlowTest.PanelHostFragment.class, null, R.style.MwmTheme);
    onMain(() -> {
      mServices.getConnectionsPresenter().search(KOELN, HENNEF, "Köln Breslauer Platz", "Hennef Markt");
      return null;
    });
    waitFor(() -> onMain(() -> {
      final ConnectionsState state = mServices.getConnectionsPresenter().getState();
      return !state.getItems().isEmpty() && state.getItems().get(0).getDbNote() != null;
    }));
    final ItineraryItem item = onMain(() -> mServices.getConnectionsPresenter().getState().getItems().get(0));
    assertEquals(mContext.getString(R.string.db_overlay_transfer_missed), item.getDbNote());
    assertTrue(item.isDbWarning());
    // Only the two DB trains were asked for, with the token, at the configured path.
    synchronized (mDbRequests)
    {
      assertEquals(2, mDbRequests.size());
      assertTrue(mDbRequests.toString(), mDbRequests.contains("/db/v1/trip 523 Bearer " + TOKEN));
      assertTrue(mDbRequests.toString(), mDbRequests.contains("/db/v1/trip 32011 Bearer " + TOKEN));
    }
    onView(withText(R.string.db_overlay_transfer_missed)).check(matches(isDisplayed()));
    SystemClock.sleep(500);
    screenshot("1-connection-list.png");

    // The details: DB label with the timetable change on the ICE, the missed transfer on the S19.
    final AtomicReference<RecyclerView> list = new AtomicReference<>();
    scenario.onFragment(fragment -> list.set(fragment.requireView().findViewById(R.id.transit_list)));
    waitFor(() -> onMain(() -> list.get().getChildCount() > 0));
    onMain(() -> {
      mServices.getConnectionsPresenter().select(0);
      return null;
    });
    // Times in the device's clock format (e.g. "5:30 AM").
    final TransitFormatter formatter = TransitServices.createFormatter(mContext);
    final String note =
        mContext.getString(R.string.db_overlay_source) + " · "
        + mContext.getString(R.string.db_overlay_timetable_changed,
                             formatter.formatTime(Instant.parse("2026-11-26T04:30:00Z"), "Europe/Berlin"),
                             formatter.formatTime(Instant.parse("2026-11-26T04:15:00Z"), "Europe/Berlin"));
    waitFor(() -> onMain(() -> !mServices.getConnectionsPresenter().getState().getLegs().isEmpty()));
    onView(withText(note)).check(matches(isDisplayed()));
    onView(withText(R.string.db_overlay_transfer_missed)).check(matches(isDisplayed()));
    SystemClock.sleep(500);
    screenshot("2-connection-details.png");
  }

  /** The departures of the place page: Transitous first, then DB's time, platform and cancellation. */
  @Test
  public void departureBoardShowsDbData() throws Exception
  {
    final FragmentScenario<PlacePageTransitDeparturesFragment> scenario = FragmentScenario.launchInContainer(
        PlacePageTransitDeparturesFragment.class, null, R.style.MwmTheme);
    final MapObject station =
        new MapObject(new FeatureId("Germany_North Rhine-Westphalia", 1, 1), MapObject.POI, "Siegburg/Bonn", "",
                      "Bahnhof", "", 50.7940, 7.2026, null, "", null, MapObject.OPENING_MODE_PREVIEW,
                      Popularity.defaultInstance(), null, 0, null, "", "", RoadWarningMarkType.UNKNOWN.ordinal(),
                      new String[] {"railway-station", "public_transport-station"});
    scenario.onFragment(fragment -> new ViewModelProvider(fragment.requireActivity())
                                        .get(PlacePageViewModel.class)
                                        .setMapObject(station));
    final TransitFormatter formatter = TransitServices.createFormatter(mContext);
    final String iceTime = formatter.formatTime(Instant.parse("2026-11-26T05:02:00Z"), "Europe/Berlin");
    // The ICE moved behind the S19 (sorted by the new time) and shows its timetable change.
    final String note = mContext.getString(R.string.db_overlay_timetable_changed,
                                           formatter.formatTime(Instant.parse("2026-11-26T05:00:00Z"), "Europe/Berlin"),
                                           formatter.formatTime(Instant.parse("2026-11-26T04:45:00Z"), "Europe/Berlin"));
    waitFor(() -> {
      try
      {
        onView(withText(note)).check(matches(isDisplayed()));
        return true;
      }
      catch (Throwable notYet)
      {
        return false;
      }
    });
    onView(withText(iceTime)).check(matches(isDisplayed()));
    synchronized (mDbRequests)
    {
      assertTrue(mDbRequests.toString(), mDbRequests.contains("/db/v1/departures null Bearer " + TOKEN));
    }
    SystemClock.sleep(500);
    screenshot("3-departures.png");
  }

  /** Saves a screenshot to the app's external files (adb pull /sdcard/Android/data/<app>/files/dboverlay). */
  private void screenshot(@NonNull String name) throws IOException
  {
    final Bitmap bitmap = InstrumentationRegistry.getInstrumentation().getUiAutomation().takeScreenshot();
    if (bitmap == null)
      return;
    final File dir = mContext.getExternalFilesDir("dboverlay");
    if (dir == null)
      return;
    try (FileOutputStream out = new FileOutputStream(new File(dir, name)))
    {
      bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
    }
  }

  private static <T> T onMain(@NonNull Callable<T> callable) throws Exception
  {
    final AtomicReference<T> result = new AtomicReference<>();
    final AtomicReference<Exception> error = new AtomicReference<>();
    InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
      try
      {
        result.set(callable.call());
      }
      catch (Exception e)
      {
        error.set(e);
      }
    });
    if (error.get() != null)
      throw error.get();
    return result.get();
  }

  private static void waitFor(@NonNull Callable<Boolean> condition) throws Exception
  {
    final long end = SystemClock.uptimeMillis() + TIMEOUT_MS;
    while (SystemClock.uptimeMillis() < end)
    {
      if (condition.call())
        return;
      SystemClock.sleep(100);
    }
    fail("Condition not met within " + TIMEOUT_MS + " ms");
  }

  @NonNull
  private static String asset(@NonNull String name) throws IOException
  {
    try (InputStream in = InstrumentationRegistry.getInstrumentation().getContext().getAssets().open("transit/" + name))
    {
      final ByteArrayOutputStream out = new ByteArrayOutputStream();
      final byte[] buffer = new byte[16384];
      int n;
      while ((n = in.read(buffer)) != -1)
        out.write(buffer, 0, n);
      return out.toString(StandardCharsets.UTF_8.name());
    }
  }
}
