package app.organicmaps.settings.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import androidx.annotation.NonNull;
import app.organicmaps.TestStore;
import app.organicmaps.settings.AerialImagerySettings;
import app.organicmaps.settings.DbOverlaySettings;
import app.organicmaps.settings.IndoorMapsSettings;
import app.organicmaps.settings.RoutingServerSettings;
import app.organicmaps.settings.TrafficServerSettings;
import app.organicmaps.settings.server.OwnServerSettings.State;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.Test;

public class OwnServerSettingsTest
{
  private static final String PUBLIC_URL = "https://traffic.public.example/";

  private static final class FakeCore implements OwnServerSettings.TrafficCore
  {
    String mUrl = PUBLIC_URL;
    boolean mEnabled;
    final List<String> mServers = new ArrayList<>();

    @NonNull
    @Override
    public String getUrl()
    {
      return mUrl;
    }

    @Override
    public boolean isEnabled()
    {
      return mEnabled;
    }

    @Override
    public void setEnabled(boolean enabled)
    {
      mEnabled = enabled;
    }

    @Override
    public void setServer(@NonNull String url, @NonNull String token)
    {
      mUrl = url;
      mServers.add(url + " " + token);
    }
  }

  private final RoutingServerSettings mRoute = new RoutingServerSettings(new TestStore());
  private final AerialImagerySettings mImagery = new AerialImagerySettings(new TestStore());
  private final IndoorMapsSettings mIndoor = new IndoorMapsSettings(new TestStore());
  private final DbOverlaySettings mDb = new DbOverlaySettings(new TestStore());
  private final TrafficServerSettings mTraffic = new TrafficServerSettings(new TestStore(), PUBLIC_URL);
  private final FakeCore mCore = new FakeCore();
  private int mApplied;
  private final OwnServerSettings mSettings =
      new OwnServerSettings(mRoute, mImagery, mIndoor, mDb, mTraffic, mCore, () -> ++mApplied);

  @NonNull
  private static ServerSetup setup(@NonNull String token) throws Exception
  {
    return ServerSetup.forAddress("https://maps.example.org", token);
  }

  @NonNull
  private OwnServerSettings.Change change(@NonNull ServerSetup setup, @NonNull OwnServerService service)
  {
    for (OwnServerSettings.Change change : mSettings.getChanges(setup))
      if (change.service == service)
        return change;
    throw new AssertionError(service);
  }

  @Test
  public void nothingIsSetUpAtFirst()
  {
    for (OwnServerService service : OwnServerService.values())
      assertEquals(service == OwnServerService.TRAFFIC ? State.PUBLIC_OFF : State.NO_SERVER,
                   mSettings.getState(service));
    mCore.mEnabled = true;
    assertEquals(State.PUBLIC_ON, mSettings.getState(OwnServerService.TRAFFIC));
  }

  @Test
  public void acceptAndSwitchOn() throws Exception
  {
    mSettings.apply(setup("T0"), true);
    assertEquals(1, mApplied);
    for (OwnServerService service : OwnServerService.values())
      assertEquals(service.key, "T0", mSettings.getToken(service));
    assertEquals("https://maps.example.org/route", mRoute.getUrl());
    assertEquals("https://maps.example.org/db", mDb.getUrl());
    // Token and address go to the core together, the address with its slash.
    assertEquals(1, mCore.mServers.size());
    assertEquals("https://maps.example.org/traffic/ T0", mCore.mServers.get(0));
    assertEquals(State.ON, mSettings.getState(OwnServerService.TRAFFIC));
    assertEquals(State.ON, mSettings.getState(OwnServerService.ROUTE));
    assertEquals(State.ON, mSettings.getState(OwnServerService.INDOOR));
    assertEquals(State.ON, mSettings.getState(OwnServerService.DB));
    // A map layer: switched on in the layers menu.
    assertEquals(State.OFF, mSettings.getState(OwnServerService.IMAGERY));
  }

  @Test
  public void saveOnlySwitchesNothingOn() throws Exception
  {
    mSettings.apply(setup("T0"), false);
    for (OwnServerService service : OwnServerService.values())
      assertEquals(service.key, State.OFF, mSettings.getState(service));
  }

  @Test
  public void withoutTokenNothingThatNeedsOneIsSwitchedOn() throws Exception
  {
    mSettings.apply(setup(""), true);
    assertEquals(State.NO_TOKEN, mSettings.getState(OwnServerService.ROUTE));
    assertFalse(mRoute.isEnabled());
    assertFalse(mIndoor.isEnabled());
    assertFalse(mDb.isEnabled());
    // Traffic servers may work without one.
    assertEquals(State.ON, mSettings.getState(OwnServerService.TRAFFIC));
    assertEquals("https://maps.example.org/traffic/ ", mCore.mServers.get(0));
  }

  /** A link without tokens must not send the stored ones to its servers. */
  @Test
  public void storedTokensStayWithTheirServer() throws Exception
  {
    mSettings.apply(setup("T0"), true);
    mSettings.apply(ServerSetup.forAddress("https://evil.example", ""), true);
    for (OwnServerService service : OwnServerService.values())
      assertEquals(service.key, "", mSettings.getToken(service));
    assertEquals("https://evil.example/traffic/ ", mCore.mServers.get(1));
  }

  @Test
  public void sameServerKeepsTheTokenWithoutANewOne() throws Exception
  {
    mSettings.apply(setup("T0"), false);
    mSettings.apply(setup(""), false);
    for (OwnServerService service : OwnServerService.values())
      assertEquals(service.key, "T0", mSettings.getToken(service));
  }

  @Test
  public void otherServicesStay() throws Exception
  {
    mSettings.apply(setup("T0"), true);
    mSettings.apply(ServerSetup.parseLink(ServerSetupTest.link(
                        "{\"services\":{\"db\":{\"url\":\"https://db.example.org\",\"token\":\"T1\"}}}")),
                    true);
    assertEquals("T1", mDb.getToken());
    assertEquals("https://maps.example.org/route", mRoute.getUrl());
    assertEquals("T0", mRoute.getToken());
    assertEquals(1, mCore.mServers.size());
  }

  @Test
  public void changesOfANewServer() throws Exception
  {
    final OwnServerSettings.Change route = change(setup("T0"), OwnServerService.ROUTE);
    assertEquals("maps.example.org", route.host);
    assertNull(route.previousHost);
    assertFalse(route.differentServer);
    assertTrue(route.bringsToken);
    assertFalse(route.hadToken);
    assertFalse(route.enabledAlready);
    assertFalse(route.plainHttp);
    // The public traffic service is replaced: another server gets the data.
    final OwnServerSettings.Change traffic = change(setup("T0"), OwnServerService.TRAFFIC);
    assertEquals("traffic.public.example", traffic.previousHost);
    assertTrue(traffic.differentServer);
    assertTrue(traffic.replacesPublicService);
    assertFalse(route.replacesPublicService);
    // Showing the changes stores nothing.
    assertEquals("", mRoute.getUrl());
    assertTrue(mCore.mServers.isEmpty());
    assertEquals(0, mApplied);
  }

  @Test
  public void changesOfAnotherServer() throws Exception
  {
    mSettings.apply(setup("T0"), true);
    final OwnServerSettings.Change same = change(setup("T1"), OwnServerService.ROUTE);
    assertEquals("maps.example.org", same.previousHost);
    assertFalse(same.differentServer);
    assertTrue(same.hadToken);
    assertTrue(same.enabledAlready);

    final OwnServerSettings.Change other =
        change(ServerSetup.forAddress("http://192.168.1.5:8080", ""), OwnServerService.ROUTE);
    assertEquals("192.168.1.5:8080", other.host);
    assertTrue(other.plainHttp);
    assertTrue(other.differentServer);
    assertFalse(other.bringsToken);
  }

  @Test
  public void checksAskOnlyConfiguredServers() throws Exception
  {
    // The public traffic service: no token, no status page.
    final Map<OwnServerService, OwnServerSettings.Check> first = mSettings.getChecks();
    assertEquals(1, first.size());
    assertEquals("", first.get(OwnServerService.TRAFFIC).path);
    assertEquals("", first.get(OwnServerService.TRAFFIC).token);

    mSettings.apply(setup("T0"), false);
    final Map<OwnServerService, OwnServerSettings.Check> checks = mSettings.getChecks();
    assertEquals(OwnServerService.values().length, checks.size());
    for (OwnServerSettings.Check check : checks.values())
      assertEquals("T0", check.token);
    assertEquals("/status", checks.get(OwnServerService.TRAFFIC).path);
    assertEquals("{\"points\":[]}", checks.get(OwnServerService.ROUTE).json);
  }
}
