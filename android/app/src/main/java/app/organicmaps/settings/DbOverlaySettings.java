package app.organicmaps.settings;

import android.content.Context;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.transit.KeyValueStore;

/**
 * "DB-Echtzeit (inoffiziell)" (better-maps, services/db-overlay): the switch, server address and device token entered
 * by the user. Off by default; nothing is compiled into the APK. Values live in the app-private "db_overlay"
 * SharedPreferences, which are not part of the backup (see backup_content.xml). The token is never logged.
 * <p>
 * Like the TraFF token, the token is bound to the origin (scheme, host, port) of the address it was entered for and
 * is only sent there: changing the address to another origin drops it. Only https:// is accepted, except for local
 * addresses (same rules as {@link RoutingServerSettings#checkUrl}).
 */
public final class DbOverlaySettings
{
  public static final String PREFS_NAME = "db_overlay";
  public static final String KEY_ENABLED = "db_overlay_enabled";
  public static final String KEY_URL = "db_overlay_url";
  public static final String KEY_TOKEN = "db_overlay_token";
  public static final String KEY_TOKEN_ORIGIN = "db_overlay_token_origin";

  @NonNull
  private final KeyValueStore mStore;

  public DbOverlaySettings(@NonNull KeyValueStore store)
  {
    mStore = store;
  }

  @NonNull
  public static DbOverlaySettings get(@NonNull Context context)
  {
    return new DbOverlaySettings(KeyValueStore.of(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)));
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
   * Stores the address. A token entered for another origin is dropped.
   *
   * @return whether a token was dropped (the user has to enter it again).
   */
  public boolean setUrl(@Nullable String url)
  {
    final String value = url == null ? "" : url.trim();
    mStore.putString(KEY_URL, value);
    return onUrlChanged(value);
  }

  /**
   * Call when the address changes to |newUrl| (e.g. after the preference stored it): drops the token if it belongs
   * to another origin.
   *
   * @return whether a token was dropped.
   */
  public boolean onUrlChanged(@Nullable String newUrl)
  {
    if (!hasToken() && getTokenOrigin().isEmpty())
      return false;
    final String o = TrafficServerSettings.origin(newUrl);
    if (o != null && o.equals(getTokenOrigin()))
      return false;
    final boolean had = hasToken();
    clearToken();
    return had;
  }

  public boolean hasToken()
  {
    final String token = mStore.getString(KEY_TOKEN, null);
    return token != null && !token.trim().isEmpty();
  }

  @NonNull
  public String getTokenOrigin()
  {
    final String o = mStore.getString(KEY_TOKEN_ORIGIN, null);
    return o == null ? "" : o;
  }

  /**
   * Stores |token| for the server at |url|. An empty token deletes the stored one.
   *
   * @return false (and nothing changed) if the token is not empty and |url| is not usable.
   */
  public boolean setToken(@Nullable String token, @Nullable String url)
  {
    if (token == null || token.trim().isEmpty())
    {
      clearToken();
      return true;
    }
    final String origin = TrafficServerSettings.origin(url);
    if (origin == null)
      return false;
    mStore.putString(KEY_TOKEN, token.trim());
    mStore.putString(KEY_TOKEN_ORIGIN, origin);
    return true;
  }

  public void clearToken()
  {
    mStore.remove(KEY_TOKEN);
    mStore.remove(KEY_TOKEN_ORIGIN);
  }

  /** The token to send to the stored address: only if it was entered for the address's origin, else "". */
  @NonNull
  public String getToken()
  {
    final String token = mStore.getString(KEY_TOKEN, null);
    final String origin = TrafficServerSettings.origin(getUrl());
    if (token == null || origin == null || !origin.equals(getTokenOrigin()))
      return "";
    return token.trim();
  }

  /** A usable server: valid address and a token for it. */
  public boolean isConfigured()
  {
    return RoutingServerSettings.checkUrl(getUrl()) == null && !getToken().isEmpty();
  }

  /** Switched on and a usable server. */
  public boolean isActive()
  {
    return isEnabled() && isConfigured();
  }
}
