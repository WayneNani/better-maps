package app.organicmaps.sdk.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import okhttp3.HttpUrl;

/**
 * Rules for addresses of servers entered by the user (better-maps): https, or plain http to local addresses only, a
 * host, a possible port, and nothing else that could hide the real target (user info) or carry data (query, fragment).
 */
public final class ServerUrls
{
  /** Why an address can't be used. */
  public enum Problem
  {
    EMPTY,
    /** Not an http(s) URL with a host, impossible port, or with user info, query or fragment. */
    INVALID,
    /** http:// to a public host: anybody on the way could read and change the traffic. */
    INSECURE
  }

  private ServerUrls() {}

  /** @return null if |url| can be used, else the problem. */
  @Nullable
  public static Problem check(@Nullable String url)
  {
    if (url == null || url.trim().isEmpty())
      return Problem.EMPTY;
    final URI uri;
    try
    {
      uri = new URI(url.trim());
    }
    catch (URISyntaxException e)
    {
      return Problem.INVALID;
    }
    final String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
    final String host = uri.getHost();
    if ((!scheme.equals("https") && !scheme.equals("http")) || host == null || host.isEmpty()
        || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null)
      return Problem.INVALID;
    // URI takes any port and some hosts that the HTTP clients refuse later with an exception.
    if (HttpUrl.parse(url.trim()) == null)
      return Problem.INVALID;
    if (scheme.equals("http") && !isLocalHost(host))
      return Problem.INSECURE;
    return null;
  }

  public static boolean isValid(@Nullable String url)
  {
    return check(url) == null;
  }

  /**
   * @return "scheme://host:port" (lower case, default port filled in) of a usable address, else null. Access tokens
   *     are bound to it.
   */
  @Nullable
  public static String origin(@Nullable String url)
  {
    if (check(url) != null)
      return null;
    final HttpUrl parsed = HttpUrl.parse(url.trim());
    return parsed == null ? null : parsed.scheme() + "://" + bracketed(parsed.host()) + ":" + parsed.port();
  }

  /** @return host of a usable address, with the port unless it is the default one, for showing it; else null. */
  @Nullable
  public static String displayHost(@Nullable String url)
  {
    if (check(url) != null)
      return null;
    final HttpUrl parsed = HttpUrl.parse(url.trim());
    if (parsed == null)
      return null;
    final String host = bracketed(parsed.host());
    return parsed.port() == HttpUrl.defaultPort(parsed.scheme()) ? host : host + ":" + parsed.port();
  }

  /**
   * An address stored by an earlier version, which also took plain http to public hosts: the same server over https,
   * so that nothing is sent in plain text and nothing goes to another server.
   *
   * @return a usable address, or null if |url| is empty or invalid.
   */
  @Nullable
  public static String migrateStored(@Nullable String url)
  {
    final Problem problem = check(url);
    if (problem == null)
      return url.trim();
    if (problem != Problem.INSECURE)
      return null;
    final URI uri = URI.create(url.trim());
    final String port = uri.getPort() == -1 || uri.getPort() == 80 ? "" : ":" + uri.getPort();
    final String secure = "https://" + uri.getHost() + port + (uri.getRawPath() == null ? "" : uri.getRawPath());
    return check(secure) == null ? secure : null;
  }

  /** Hosts for which plain http is accepted: loopback, the emulator's host, private IPv4 networks, mDNS names. */
  public static boolean isLocalHost(@NonNull String host)
  {
    final String h = host.toLowerCase(Locale.ROOT);
    if (h.equals("localhost") || h.endsWith(".local") || h.equals("[::1]") || h.equals("::1"))
      return true;
    final String[] parts = h.split("\\.", -1);
    if (parts.length != 4)
      return false;
    final int[] octets = new int[4];
    for (int i = 0; i < 4; ++i)
    {
      if (parts[i].isEmpty() || parts[i].length() > 3)
        return false;
      for (int c = 0; c < parts[i].length(); ++c)
        if (parts[i].charAt(c) < '0' || parts[i].charAt(c) > '9')
          return false;
      octets[i] = Integer.parseInt(parts[i]);
      if (octets[i] > 255)
        return false;
    }
    return octets[0] == 127 || octets[0] == 10 || (octets[0] == 192 && octets[1] == 168)
 || (octets[0] == 172 && octets[1] >= 16 && octets[1] <= 31);
  }

  @NonNull
  private static String bracketed(@NonNull String host)
  {
    return host.indexOf(':') >= 0 ? "[" + host + "]" : host;
  }
}
