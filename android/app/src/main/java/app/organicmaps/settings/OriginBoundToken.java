package app.organicmaps.settings;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.sdk.util.ServerUrls;
import app.organicmaps.transit.KeyValueStore;

/**
 * Access token of an own server together with the origin (scheme, host, port) of the address it was entered for. It is
 * only given out for that origin: another server never gets it. Shared by the settings of the routing, aerial imagery
 * and indoor maps servers; the traffic and DB settings work the same way.
 * <p>
 * Tokens stored by earlier versions have no origin. They belong to the address they are stored with and get its
 * origin as soon as the address changes. The same goes for a token entered before the address.
 */
final class OriginBoundToken
{
  static final String ORIGIN_SUFFIX = "_origin";

  @NonNull
  private final KeyValueStore mStore;
  @NonNull
  private final String mKeyToken;
  @NonNull
  private final String mKeyOrigin;

  OriginBoundToken(@NonNull KeyValueStore store, @NonNull String keyToken)
  {
    mStore = store;
    mKeyToken = keyToken;
    mKeyOrigin = keyToken + ORIGIN_SUFFIX;
  }

  /** @return the token for |url|, "" if there is none or it belongs to another server. */
  @NonNull
  String get(@NonNull String url)
  {
    final String bound = getOrigin();
    if (!bound.isEmpty() && !bound.equals(ServerUrls.origin(url)))
      return "";
    return getStored();
  }

  /** Stores |token| for the server at |url|; an empty token deletes the stored one. */
  void set(@Nullable String token, @NonNull String url)
  {
    if (token == null || token.trim().isEmpty())
    {
      clear();
      return;
    }
    mStore.putString(mKeyToken, token.trim());
    bind(ServerUrls.origin(url));
  }

  /**
   * Call before the address changes from |oldUrl| to |newUrl|: drops the token if it belongs to another server.
   *
   * @return whether a token was dropped (the user has to enter it again).
   */
  boolean onUrlChanged(@NonNull String oldUrl, @NonNull String newUrl)
  {
    if (getStored().isEmpty())
      return false;
    final String newOrigin = ServerUrls.origin(newUrl);
    String bound = getOrigin();
    if (bound.isEmpty())
    {
      final String oldOrigin = ServerUrls.origin(oldUrl);
      if (oldOrigin == null && oldUrl.isEmpty())
      {
        // Entered before the address: it belongs to the first usable one.
        bind(newOrigin);
        return false;
      }
      bound = oldOrigin == null ? "" : oldOrigin;
    }
    if (bound.equals(newOrigin))
    {
      bind(newOrigin);
      return false;
    }
    clear();
    return true;
  }

  @NonNull
  private String getStored()
  {
    final String token = mStore.getString(mKeyToken, null);
    return token == null ? "" : token.trim();
  }

  @NonNull
  private String getOrigin()
  {
    final String origin = mStore.getString(mKeyOrigin, null);
    return origin == null ? "" : origin;
  }

  private void bind(@Nullable String origin)
  {
    if (origin == null)
      mStore.remove(mKeyOrigin);
    else
      mStore.putString(mKeyOrigin, origin);
  }

  private void clear()
  {
    mStore.remove(mKeyToken);
    mStore.remove(mKeyOrigin);
  }
}
