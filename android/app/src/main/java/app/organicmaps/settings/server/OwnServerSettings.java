package app.organicmaps.settings.server;

import android.content.Context;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.sdk.util.Config;
import app.organicmaps.sdk.util.ServerUrls;
import app.organicmaps.settings.AerialImagerySettings;
import app.organicmaps.settings.DbOverlaySettings;
import app.organicmaps.settings.IndoorMapsSettings;
import app.organicmaps.settings.RoutingServerSettings;
import app.organicmaps.settings.TrafficServerSettings;
import app.organicmaps.transit.TransitServices;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * One view on the settings of all own servers. The values stay where they are (one settings class per service, with
 * its own screen); this class only reads them and takes over a {@link ServerSetup} the user has agreed to.
 */
public final class OwnServerSettings
{
  /** State of a service for the overview. */
  public enum State
  {
    /** No server address. */
    NO_SERVER,
    /** An address without the token it needs. */
    NO_TOKEN,
    /** Set up but switched off. */
    OFF,
    ON,
    /** Traffic only: a public service of somebody else. */
    PUBLIC_OFF,
    PUBLIC_ON
  }

  /** The traffic settings live in the core; a fake in tests. */
  interface TrafficCore
  {
    @NonNull
    String getUrl();

    boolean isEnabled();

    void setEnabled(boolean enabled);

    /** Passes on |url| and |token| ("" for none) together: the token must never reach another address. */
    void setServer(@NonNull String url, @NonNull String token);
  }

  /** Called after a setup was taken over, to pass the settings to the core. */
  interface Applier
  {
    void applyToCore();
  }

  /** What a setup changes for one service, for the dialog. */
  public static final class Change
  {
    @NonNull
    public final OwnServerService service;
    /** Host of the new address, with the port if it is not the usual one. */
    @NonNull
    public final String host;
    /** The address is not encrypted (local servers only). */
    public final boolean plainHttp;
    /** Host of the address that is replaced, null if there is none. */
    @Nullable
    public final String previousHost;
    /** Another server than before gets the data of this service. */
    public final boolean differentServer;
    /** The replaced address is a public service of somebody else, not an own server. */
    public final boolean replacesPublicService;
    public final boolean bringsToken;
    public final boolean hadToken;
    /** The service is on already and uses the new server at once. */
    public final boolean enabledAlready;

    Change(@NonNull OwnServerService service, @NonNull String url, @NonNull String token, @NonNull String previousUrl,
           boolean replacesPublicService, boolean hadToken, boolean enabledAlready)
    {
      this.service = service;
      this.host = String.valueOf(ServerUrls.displayHost(url));
      this.plainHttp = String.valueOf(ServerUrls.origin(url)).startsWith("http://");
      this.previousHost = previousUrl.isEmpty() ? null : displayHost(previousUrl);
      this.differentServer =
          !previousUrl.isEmpty() && !String.valueOf(ServerUrls.origin(url)).equals(ServerUrls.origin(previousUrl));
      this.replacesPublicService = replacesPublicService;
      this.bringsToken = !token.isEmpty();
      this.hadToken = hadToken;
      this.enabledAlready = enabledAlready;
    }

    @NonNull
    private static String displayHost(@NonNull String url)
    {
      final String host = ServerUrls.displayHost(url);
      return host == null ? url : host;
    }
  }

  /** A request that tells whether a service works. */
  static final class Check
  {
    @NonNull
    final String url;
    /** See ServerProbe.probe(). */
    @NonNull
    final String path;
    @Nullable
    final String json;
    @NonNull
    final String token;

    Check(@NonNull String url, @NonNull String path, @Nullable String json, @NonNull String token)
    {
      this.url = url;
      this.path = path;
      this.json = json;
      this.token = token;
    }
  }

  @NonNull
  private final RoutingServerSettings mRoute;
  @NonNull
  private final AerialImagerySettings mImagery;
  @NonNull
  private final IndoorMapsSettings mIndoor;
  @NonNull
  private final DbOverlaySettings mDb;
  @NonNull
  private final TrafficServerSettings mTraffic;
  @NonNull
  private final TrafficCore mTrafficCore;
  @NonNull
  private final Applier mApplier;

  OwnServerSettings(@NonNull RoutingServerSettings route, @NonNull AerialImagerySettings imagery,
                    @NonNull IndoorMapsSettings indoor, @NonNull DbOverlaySettings db,
                    @NonNull TrafficServerSettings traffic, @NonNull TrafficCore trafficCore, @NonNull Applier applier)
  {
    mRoute = route;
    mImagery = imagery;
    mIndoor = indoor;
    mDb = db;
    mTraffic = traffic;
    mTrafficCore = trafficCore;
    mApplier = applier;
  }

  /** Needs the initialized core. */
  @NonNull
  public static OwnServerSettings get(@NonNull Context context)
  {
    final Context app = context.getApplicationContext();
    return new OwnServerSettings(RoutingServerSettings.get(app), AerialImagerySettings.get(app),
                                 IndoorMapsSettings.get(app), DbOverlaySettings.get(app),
                                 TrafficServerSettings.get(app), new ConfigTrafficCore(), () -> {
                                   RoutingServerSettings.applyToCore(app);
                                   AerialImagerySettings.applyToCore(app);
                                   IndoorMapsSettings.applyToCore(app);
                                   TransitServices.get(app).onDbOverlaySettingsChanged();
                                 });
  }

  @NonNull
  public String getUrl(@NonNull OwnServerService service)
  {
    switch (service)
    {
    case ROUTE: return mRoute.getUrl();
    case IMAGERY: return mImagery.getUrl();
    case INDOOR: return mIndoor.getUrl();
    case DB: return mDb.getUrl();
    default: return mTrafficCore.getUrl().trim();
    }
  }

  /** The token for the current address, "" if there is none. */
  @NonNull
  String getToken(@NonNull OwnServerService service)
  {
    switch (service)
    {
    case ROUTE: return mRoute.getToken();
    case IMAGERY: return mImagery.getToken();
    case INDOOR: return mIndoor.getToken();
    case DB: return mDb.getToken();
    default: return mTraffic.tokenFor(getUrl(service));
    }
  }

  public boolean isEnabled(@NonNull OwnServerService service)
  {
    switch (service)
    {
    case ROUTE: return mRoute.isEnabled();
    case IMAGERY: return mImagery.isEnabled();
    case INDOOR: return mIndoor.isEnabled();
    case DB: return mDb.isEnabled();
    default: return mTrafficCore.isEnabled();
    }
  }

  @NonNull
  public State getState(@NonNull OwnServerService service)
  {
    final String url = getUrl(service);
    if (!ServerUrls.isValid(url))
      return State.NO_SERVER;
    final boolean enabled = isEnabled(service);
    if (service == OwnServerService.TRAFFIC && mTraffic.isPublicService(url))
      return enabled ? State.PUBLIC_ON : State.PUBLIC_OFF;
    // A traffic server may work without a token, the others don't.
    if (service != OwnServerService.TRAFFIC && getToken(service).isEmpty())
      return State.NO_TOKEN;
    return enabled ? State.ON : State.OFF;
  }

  /** Requests for all services with a server. They need the token but contain no real position. */
  @NonNull
  Map<OwnServerService, Check> getChecks()
  {
    final Map<OwnServerService, Check> checks = new EnumMap<>(OwnServerService.class);
    for (OwnServerService service : OwnServerService.values())
    {
      final String url = getUrl(service);
      if (ServerUrls.isValid(url))
        checks.put(service, createCheck(service, url, getToken(service)));
    }
    return checks;
  }

  @NonNull
  private Check createCheck(@NonNull OwnServerService service, @NonNull String url, @NonNull String token)
  {
    switch (service)
    {
    // An empty route: the server complains about the points after it has accepted the token.
    case ROUTE: return new Check(url, "/v1/route", "{\"points\":[]}", token);
    case IMAGERY: return new Check(url, "/v1/attribution", null, token);
    // A fixed spot in the Atlantic.
    case INDOOR: return new Check(url, "/v1/venues?bbox=0,0,0.01,0.01", null, token);
    case DB: return new Check(url, "/v1/status", null, token);
    default:
      // Services of somebody else have no status page; just see whether they are there.
      return mTraffic.isPublicService(url) ? new Check(url, "", null, "") : new Check(url, "/status", null, token);
    }
  }

  /** What {@link #apply} would change, in the order of the services. */
  @NonNull
  public List<Change> getChanges(@NonNull ServerSetup setup)
  {
    final List<Change> changes = new ArrayList<>();
    for (Map.Entry<OwnServerService, ServerSetup.Entry> e : setup.getServices().entrySet())
    {
      final OwnServerService service = e.getKey();
      final boolean isPublic = service == OwnServerService.TRAFFIC && mTraffic.isPublicService(getUrl(service));
      changes.add(new Change(service, e.getValue().url, e.getValue().token, getUrl(service), isPublic,
                             !getToken(service).isEmpty(), isEnabled(service)));
    }
    return changes;
  }

  /**
   * Stores the addresses and tokens of |setup|. Services that are not part of it stay as they are. Call only after the
   * user has agreed.
   *
   * @param enable also switch the services on. The aerial imagery is a map layer and is left to the layers menu.
   */
  public void apply(@NonNull ServerSetup setup, boolean enable)
  {
    for (Map.Entry<OwnServerService, ServerSetup.Entry> e : setup.getServices().entrySet())
    {
      final String url = e.getValue().url;
      final String token = e.getValue().token;
      switch (e.getKey())
      {
      case ROUTE:
        mRoute.setUrl(url);
        if (!token.isEmpty())
          mRoute.setToken(token);
        if (enable && mRoute.hasToken())
          mRoute.setEnabled(true);
        break;
      case IMAGERY:
        mImagery.setUrl(url);
        if (!token.isEmpty())
          mImagery.setToken(token);
        break;
      case INDOOR:
        mIndoor.setUrl(url);
        if (!token.isEmpty())
          mIndoor.setToken(token);
        if (enable && mIndoor.isConfigured())
          mIndoor.setEnabled(true);
        break;
      case DB:
        mDb.setUrl(url);
        if (!token.isEmpty())
          mDb.setToken(token, url);
        if (enable && mDb.isConfigured())
          mDb.setEnabled(true);
        break;
      case TRAFFIC:
        mTraffic.onUrlChanged(url);
        if (!token.isEmpty())
          mTraffic.setToken(token, url);
        mTrafficCore.setServer(url, mTraffic.tokenFor(url));
        if (enable)
          mTrafficCore.setEnabled(true);
        break;
      }
    }
    mApplier.applyToCore();
  }

  private static final class ConfigTrafficCore implements TrafficCore
  {
    @NonNull
    @Override
    public String getUrl()
    {
      final String url = Config.getTrafficHttpUrl();
      return url == null ? "" : url;
    }

    @Override
    public boolean isEnabled()
    {
      return Config.getTrafficHttpEnabled();
    }

    @Override
    public void setEnabled(boolean enabled)
    {
      if (Config.getTrafficHttpEnabled() != enabled)
        Config.setTrafficHttpEnabled(enabled);
    }

    @Override
    public void setServer(@NonNull String url, @NonNull String token)
    {
      // Each call takes effect at once: no combination of the new token with the old address or the other way round.
      Config.setTrafficHttpToken("");
      Config.setTrafficHttpUrl(url);
      Config.setTrafficHttpToken(token);
    }
  }
}
