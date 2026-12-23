package app.organicmaps.settings.server;

import androidx.annotation.NonNull;
import androidx.annotation.StringRes;
import app.organicmaps.R;

/** The services that can run on the user's own server, in the order they are shown. */
public enum OwnServerService
{
  // The trailing slash matters: the app posts to exactly this address.
  TRAFFIC("traffic", "/traffic/", R.string.own_server_traffic, R.string.own_server_traffic_sends),
  ROUTE("route", "/route", R.string.own_server_route, R.string.own_server_route_sends),
  IMAGERY("imagery", "/imagery", R.string.own_server_imagery, R.string.own_server_imagery_sends),
  INDOOR("indoor", "/indoor", R.string.own_server_indoor, R.string.own_server_indoor_sends),
  DB("db", "/db", R.string.own_server_db, R.string.own_server_db_sends);

  /** Name in the setup code. */
  @NonNull
  public final String key;
  /** Path below the common server address, see services/DEPLOY.md. */
  @NonNull
  public final String defaultPath;
  @StringRes
  public final int title;
  /** What the service gets to know. */
  @StringRes
  public final int sends;

  OwnServerService(@NonNull String key, @NonNull String defaultPath, @StringRes int title, @StringRes int sends)
  {
    this.key = key;
    this.defaultPath = defaultPath;
    this.title = title;
    this.sends = sends;
  }
}
