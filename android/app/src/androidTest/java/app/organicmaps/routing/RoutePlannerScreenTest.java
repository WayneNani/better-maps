package app.organicmaps.routing;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.RootMatchers.isDialog;
import static androidx.test.espresso.matcher.ViewMatchers.isDisplayed;
import static androidx.test.espresso.matcher.ViewMatchers.withContentDescription;
import static androidx.test.espresso.matcher.ViewMatchers.withId;
import static androidx.test.espresso.matcher.ViewMatchers.withText;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.net.Uri;
import android.os.SystemClock;
import android.view.View;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;
import androidx.test.espresso.ViewInteraction;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry;
import androidx.test.runner.lifecycle.Stage;
import app.organicmaps.MwmActivity;
import app.organicmaps.R;
import app.organicmaps.SplashActivity;
import app.organicmaps.sdk.maplayer.Mode;
import app.organicmaps.sdk.routing.RoutingController;
import app.organicmaps.sdk.transit.OnlineTransitService;
import app.organicmaps.sdk.transit.TransitServiceConfig;
import app.organicmaps.sdk.transit.provider.TransitousProvider;
import app.organicmaps.transit.ConnectionsState;
import app.organicmaps.transit.TransitConsent;
import app.organicmaps.transit.TransitServices;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Collection;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * The route planner over the map in the real app (the emulator has the map of Berlin): the bars after a rotation, the
 * connections beside the map in landscape, their age and refresh, and the map layers. Connections come from a local
 * server with a recorded response, moved to the present.
 */
@RunWith(AndroidJUnit4.class)
public class RoutePlannerScreenTest
{
  private static final String POINTS =
      "cm://route?sll=52.5250,13.3694&saddr=Hauptbahnhof&dll=52.5219,13.4132&daddr=Alexanderplatz&type=";
  private static final Instant RECORDED = Instant.parse("2026-10-25T16:29:00Z");
  private static final Pattern TIME = Pattern.compile("20\\d\\d-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\dZ");
  private static final long TIMEOUT_MS = 40_000;

  private final Instrumentation mInstrumentation = InstrumentationRegistry.getInstrumentation();
  private final Context mContext = mInstrumentation.getTargetContext();
  private MockWebServer mServer;
  private TransitServices mServices;

  @Before
  public void setUp() throws Exception
  {
    final Instant first = Instant.now().plusSeconds(5 * 60);
    final String plan = moved(asset("plan_hbf_alex.json"), first.getEpochSecond() - RECORDED.getEpochSecond());
    mServer = new MockWebServer();
    mServer.setDispatcher(new Dispatcher() {
      @NonNull
      @Override
      public MockResponse dispatch(@NonNull RecordedRequest request)
      {
        if (request.getPath() == null || !request.getPath().contains("/plan"))
          return new MockResponse().setResponseCode(404);
        return new MockResponse().setHeader("Content-Type", "application/json").setBody(plan);
      }
    });
    mServer.start();
    final String url = mServer.url("/").toString();
    onMain(() -> {
      mServices = TransitServices.get(mContext);
      mServices.getConsent().reset();
      mServices.setProviderForTesting(new TransitousProvider(
          new OnlineTransitService(TransitServiceConfig.builder("better-maps-test").setBaseUrl(url).build(),
                                   androidx.core.content.ContextCompat.getMainExecutor(mContext))));
      return null;
    });
  }

  @After
  public void tearDown() throws Exception
  {
    onMain(() -> {
      RoutingController.get().cancel();
      mServices.getConnectionsPresenter().clear();
      mServices.getConsent().reset();
      return null;
    });
    mInstrumentation.getUiAutomation().setRotation(UiAutomation.ROTATION_FREEZE_0);
    mInstrumentation.getUiAutomation().setRotation(UiAutomation.ROTATION_UNFREEZE);
    mServer.shutdown();
  }

  private void open(@NonNull String type) throws Exception
  {
    final Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(POINTS + type), mContext, SplashActivity.class);
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    mContext.startActivity(intent);
    waitFor("route planner", () -> isShown(R.id.routing_plan_frame));
    // A second route link in the same app session sets the points but does not always build the route (also without
    // this test); build it like the "rebuild" of the route planner.
    SystemClock.sleep(3000);
    onMain(() -> {
      final RoutingController controller = RoutingController.get();
      if (!controller.isBuilding() && !controller.isBuilt())
        controller.rebuildLastRoute();
      return null;
    });
  }

  private void grantConsent() throws Exception
  {
    onMain(() -> {
      mServices.getConsent().grant(System.currentTimeMillis());
      mServices.onConsentChanged();
      return null;
    });
  }

  private void rotate(boolean landscape) throws Exception
  {
    final Activity before = activity();
    mInstrumentation.getUiAutomation().setRotation(landscape ? UiAutomation.ROTATION_FREEZE_90
                                                             : UiAutomation.ROTATION_FREEZE_0);
    waitFor("rotation", () -> {
      final Activity now = activity();
      return now != null && now != before && isShown(R.id.routing_plan_frame);
    });
  }

  /** The view system reported the bar as shown even when it was not drawn, so this looks at the screen. */
  private void checkTopBarDrawn(@NonNull String when) throws Exception
  {
    waitFor("top bar drawn " + when, () -> {
      final Rect bar = new Rect();
      final int expected = onMain(() -> {
        final View toolbar = activity().findViewById(R.id.routing_plan_frame).findViewById(R.id.toolbar);
        final int[] location = new int[2];
        toolbar.getLocationOnScreen(location);
        if (toolbar.getHeight() < 8 || location[1] < 0)
          return 0;
        bar.set(location[0], location[1], location[0] + toolbar.getWidth(), location[1] + toolbar.getHeight());
        final Bitmap bitmap = Bitmap.createBitmap(toolbar.getWidth(), toolbar.getHeight(), Bitmap.Config.ARGB_8888);
        toolbar.draw(new Canvas(bitmap));
        return bitmap.getPixel(toolbar.getWidth() / 2, toolbar.getHeight() - 4);
      });
      final Bitmap screen = mInstrumentation.getUiAutomation().takeScreenshot();
      if (screen == null || bar.isEmpty() || bar.bottom > screen.getHeight())
        return false;
      final int actual = screen.getPixel(bar.centerX(), bar.bottom - 4);
      return Math.abs(Color.red(expected) - Color.red(actual)) < 12
   && Math.abs(Color.green(expected) - Color.green(actual)) < 12
   && Math.abs(Color.blue(expected) - Color.blue(actual)) < 12;
    });
  }

  @Test
  public void topBarIsDrawnAfterRotations() throws Exception
  {
    open("vehicle");
    checkTopBarDrawn("at first");
    rotate(true);
    checkTopBarDrawn("in landscape");
    // All map buttons can be reached between the bars.
    waitFor("zoom button", () -> onMain(() -> {
              final View zoom = activity().findViewById(R.id.nav_zoom_in);
              final Rect visible = new Rect();
              return zoom != null && zoom.getHeight() > 0 && zoom.getGlobalVisibleRect(visible)
           && visible.height() == zoom.getHeight();
            }));
    rotate(false);
    checkTopBarDrawn("in portrait again");
  }

  @Test
  public void connectionsAreBesideTheMapInLandscape() throws Exception
  {
    grantConsent();
    open("transit");
    waitForConnections();
    rotate(true);
    waitFor("sheet beside the map", () -> onMain(() -> {
              final View map = activity().findViewById(R.id.map);
              final View menu = activity().findViewById(R.id.menu_frame);
              return menu.getWidth() > 0 && menu.getWidth() <= map.getWidth() / 2;
            }));
    onView(withId(R.id.transit_from_name)).check(matches(isDisplayed()));
    onView(withId(R.id.transit_to_name)).check(matches(isDisplayed()));
    checkTopBarDrawn("in landscape");
    rotate(false);
    waitFor("sheet below the map", () -> onMain(() -> {
              final View map = activity().findViewById(R.id.map);
              return activity().findViewById(R.id.menu_frame).getWidth() == map.getWidth();
            }));
    // The connections were asked for once.
    assertEquals(1, mServer.getRequestCount());

    // Another router type gets the whole width in landscape.
    rotate(true);
    onMain(() -> activity().findViewById(R.id.vehicle).performClick());
    waitFor("menu over the whole width", () -> onMain(() -> {
              final View map = activity().findViewById(R.id.map);
              return activity().findViewById(R.id.menu_frame).getWidth() == map.getWidth();
            }));
  }

  @Test
  public void questionForConsentSurvivesARotation() throws Exception
  {
    open("transit");
    waitDialog();
    rotate(true);
    waitDialog();
    assertEquals(TransitConsent.State.UNDECIDED, onMain(() -> mServices.getConsent().getState()));
    tap(onView(withText(R.string.transit_consent_accept)).inRoot(isDialog()));
    waitForConnections();
  }

  @Test
  public void failedRefreshSaysOfflineAndKeepsTheConnections() throws Exception
  {
    grantConsent();
    open("transit");
    waitForConnections();
    onView(withId(R.id.transit_attribution))
        .check(matches(withText(containsString(mContext.getString(R.string.transit_departures_updated, "").trim()))));
    onView(withId(R.id.transit_refresh))
        .check(matches(allOf(isDisplayed(), withContentDescription(R.string.transit_refresh))));

    // Right after an answer there is nothing newer to ask for.
    SystemClock.sleep(11_000);
    mServer.shutdown();
    tap(onView(withId(R.id.transit_refresh)));
    waitFor("offline hint", () -> onMain(() -> {
              final TextView footer = activity().findViewById(R.id.transit_attribution);
              return footer.getText().toString().startsWith(mContext.getString(R.string.transit_offline));
            }));
    assertFalse(onMain(() -> mServices.getConnectionsPresenter().getState().getItems().isEmpty()));
  }

  @Test
  public void trafficIsSwitchedIndependentlyOfTheSubway() throws Exception
  {
    final boolean subway = onMain(() -> Mode.SUBWAY.isEnabled(mContext));
    final boolean traffic = onMain(() -> Mode.TRAFFIC.isEnabled(mContext));
    open("vehicle");
    try
    {
      onMain(() -> {
        RoutingController.get().cancel();
        Mode.TRAFFIC.setEnabled(mContext, false);
        Mode.SUBWAY.setEnabled(mContext, true);
        return null;
      });
      waitFor("layers button", () -> onMain(() -> {
                final View button = activity().findViewById(R.id.layers_button);
                return button != null && button.isShown() && button.performClick();
              }));
      final String name = mContext.getString(R.string.button_layer_traffic);
      waitFor("traffic off", () -> isLayerSelected(name) == Boolean.FALSE);
      tap(onView(withContentDescription(name)));
      waitFor("traffic on", () -> isLayerSelected(name) == Boolean.TRUE);
      assertTrue(onMain(() -> Mode.TRAFFIC.isEnabled(mContext) && Mode.SUBWAY.isEnabled(mContext)));
      tap(onView(withContentDescription(name)));
      waitFor("traffic off again", () -> isLayerSelected(name) == Boolean.FALSE);
      assertFalse(onMain(() -> Mode.TRAFFIC.isEnabled(mContext)));
    }
    finally
    {
      onMain(() -> {
        Mode.TRAFFIC.setEnabled(mContext, traffic);
        Mode.SUBWAY.setEnabled(mContext, subway);
        return null;
      });
    }
  }

  private Boolean isLayerSelected(@NonNull String name)
  {
    final AtomicReference<Boolean> selected = new AtomicReference<>();
    try
    {
      onView(allOf(withId(R.id.btn), withContentDescription(name)))
          .check((view, e) -> selected.set(view == null ? null : view.isSelected()));
    }
    catch (RuntimeException e)
    {
      return null;
    }
    return selected.get();
  }

  /** Dialogs and sheets slide in (animations are on): a tap right away would miss the button. */
  private static void tap(@NonNull ViewInteraction view)
  {
    SystemClock.sleep(1000);
    view.perform(click());
  }

  private void waitForConnections() throws Exception
  {
    try
    {
      waitFor("connections", () -> onMain(() -> {
                final RecyclerView list = activity().findViewById(R.id.transit_list);
                return list != null && list.isShown() && list.getChildCount() > 1
             && !mServices.getConnectionsPresenter().getState().getItems().isEmpty();
              }));
    }
    catch (AssertionError e)
    {
      throw new AssertionError(onMain(() -> {
                                 final ConnectionsState state = mServices.getConnectionsPresenter().getState();
                                 return e.getMessage() + ", consent " + mServices.getConsent().getState()
                               + ", building " + RoutingController.get().isBuilding() + ", external "
                               + RoutingController.get().isExternalRoute() + ", loading " + state.isLoading()
                               + ", items " + state.getItems().size() + ", error " + state.getError() + ", requests "
                               + mServer.getRequestCount();
                               }),
                               e);
    }
  }

  private void waitDialog() throws Exception
  {
    waitFor("question for consent", () -> {
      try
      {
        onView(withText(R.string.transit_consent_title)).inRoot(isDialog()).check(matches(isDisplayed()));
        return true;
      }
      catch (RuntimeException | AssertionError e)
      {
        return false;
      }
    });
  }

  private boolean isShown(int id) throws Exception
  {
    return onMain(() -> {
      final Activity activity = activity();
      final View view = activity == null ? null : activity.findViewById(id);
      return view != null && view.isShown() && view.getHeight() > 0;
    });
  }

  /** The resumed map screen or null. */
  private Activity activity() throws Exception
  {
    final AtomicReference<Activity> result = new AtomicReference<>();
    final Runnable find = () ->
    {
      final Collection<Activity> resumed =
          ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED);
      for (Activity a : resumed)
        if (a instanceof MwmActivity)
          result.set(a);
    };
    if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
      find.run();
    else
      mInstrumentation.runOnMainSync(find);
    return result.get();
  }

  private <T> T onMain(@NonNull Callable<T> callable) throws Exception
  {
    final AtomicReference<T> result = new AtomicReference<>();
    final AtomicReference<Exception> error = new AtomicReference<>();
    mInstrumentation.runOnMainSync(() -> {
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

  private static void waitFor(@NonNull String what, @NonNull Callable<Boolean> condition) throws Exception
  {
    final long end = SystemClock.uptimeMillis() + TIMEOUT_MS;
    while (SystemClock.uptimeMillis() < end)
    {
      try
      {
        if (condition.call())
          return;
      }
      catch (NullPointerException ignored)
      {
        // The screen is being created again.
      }
      SystemClock.sleep(200);
    }
    fail("Not within " + TIMEOUT_MS + " ms: " + what);
  }

  @NonNull
  private static String moved(@NonNull String json, long seconds)
  {
    final Matcher matcher = TIME.matcher(json);
    final StringBuffer result = new StringBuffer();
    while (matcher.find())
      matcher.appendReplacement(result, Instant.parse(matcher.group()).plusSeconds(seconds).toString());
    matcher.appendTail(result);
    return result.toString();
  }

  @NonNull
  private static String asset(@NonNull String name) throws IOException
  {
    // Assets of the test APK: the SDK's recorded MOTIS responses (see build.gradle.kts).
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
