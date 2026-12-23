package app.organicmaps.settings;

import android.content.Context;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.sdk.Framework;
import app.organicmaps.sdk.util.ServerUrls;
import app.organicmaps.sdk.util.log.Logger;
import app.organicmaps.transit.KeyValueStore;

/**
 * Server-assisted car routing (better-maps, services/route-server): long car routes follow the way of a routing
 * server across the maps and are only refined on the phone. Off by default; the URL and the device token are entered
 * by the user. Values live in the app-private "routing_server" SharedPreferences, which are not part of the backup
 * (see backup_content.xml). The token is never logged.
 */
public final class RoutingServerSettings
{
  private static final String TAG = RoutingServerSettings.class.getSimpleName();

  /** Name of the SharedPreferences file. */
  public static final String PREFS_NAME = "routing_server";

  public static final String KEY_ENABLED = "routing_server_enabled";
  public static final String KEY_URL = "routing_server_url";
  public static final String KEY_TOKEN = "routing_server_token";

  /** Why a URL can't be used. */
  public enum UrlProblem
  {
    EMPTY,
    /** Not an http(s) URL with a host, or with user info, query or fragment. */
    INVALID,
    /** http:// to a public host would send the token in plain text. */
    INSECURE
  }

  /** Where the settings go to (the core in the app, a fake in tests). */
  public interface CoreSink
  {
    void setRoutingServer(@NonNull String url, @NonNull String token);
  }

  @NonNull
  private final KeyValueStore mStore;
  @NonNull
  private final OriginBoundToken mToken;

  public RoutingServerSettings(@NonNull KeyValueStore store)
  {
    mStore = store;
    mToken = new OriginBoundToken(store, KEY_TOKEN);
  }

  @NonNull
  public static RoutingServerSettings get(@NonNull Context context)
  {
    return new RoutingServerSettings(
        KeyValueStore.of(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)));
  }

  /** Passes the current settings to the core. Call after the framework is initialized and after each change. */
  public static void applyToCore(@NonNull Context context)
  {
    final boolean active = get(context).apply(Framework::nativeSetRoutingServer);
    Logger.i(TAG, "Server-assisted routing " + (active ? "on" : "off"));
  }

  public boolean isEnabled()
  {
    return mStore.getBoolean(KEY_ENABLED, false);
  }

  public void setEnabled(boolean enabled)
  {
    mStore.putBoolean(KEY_ENABLED, enabled);
  }

  @NonNull
  public String getUrl()
  {
    final String url = mStore.getString(KEY_URL, null);
    return url == null ? "" : url.trim();
  }

  /**
   * Stores the address. A token entered for another server is dropped.
   *
   * @return whether a token was dropped (the user has to enter it again).
   */
  public boolean setUrl(@Nullable String url)
  {
    final boolean dropped = onUrlChanged(url);
    mStore.putString(KEY_URL, url == null ? "" : url.trim());
    return dropped;
  }

  /** Call before the preference stores |newUrl|, see {@link #setUrl}. */
  public boolean onUrlChanged(@Nullable String newUrl)
  {
    return mToken.onUrlChanged(getUrl(), newUrl == null ? "" : newUrl.trim());
  }

  /** The token for the stored address, "" if there is none. */
  @NonNull
  public String getToken()
  {
    return mToken.get(getUrl());
  }

  public boolean hasToken()
  {
    return !getToken().isEmpty();
  }

  /** Stores the token for the stored address; an empty one deletes it. */
  public void setToken(@Nullable String token)
  {
    mToken.set(token, getUrl());
  }

  /** True if switched on with a usable URL and a token. */
  public boolean isActive()
  {
    return isEnabled() && checkUrl(getUrl()) == null && hasToken();
  }

  /**
   * Passes the settings to |sink|: URL and token if active, else empty strings (off).
   *
   * @return whether server-assisted routing is on.
   */
  public boolean apply(@NonNull CoreSink sink)
  {
    final boolean active = isActive();
    if (active)
      sink.setRoutingServer(getUrl(), getToken());
    else
      sink.setRoutingServer("", "");
    return active;
  }

  /** @return null if |url| can be used, else the problem; the rules of all own servers ({@link ServerUrls}). */
  @Nullable
  public static UrlProblem checkUrl(@Nullable String url)
  {
    final ServerUrls.Problem problem = ServerUrls.check(url);
    if (problem == null)
      return null;
    switch (problem)
    {
    case EMPTY: return UrlProblem.EMPTY;
    case INSECURE: return UrlProblem.INSECURE;
    default: return UrlProblem.INVALID;
    }
  }
}
