package app.organicmaps.maplayer;

import app.organicmaps.sdk.util.Config;

/** better-maps: tells whether the traffic layer has a source to get messages from. */
public final class TrafficSources
{
  private TrafficSources() {}

  /** Whether any source is set up in the traffic settings. */
  public static boolean isConfigured()
  {
    return isConfigured(Config.getTrafficHttpEnabled(), Config.getTrafficHttpUrl(), Config.getTrafficApps(),
                        Config.getTrafficLegacyEnabled());
  }

  static boolean isConfigured(boolean httpEnabled, String httpUrl, String[] apps, boolean legacyEnabled)
  {
    if (httpEnabled && httpUrl != null && !httpUrl.trim().isEmpty())
      return true;
    return legacyEnabled || hasApp(apps);
  }

  private static boolean hasApp(String[] apps)
  {
    if (apps == null)
      return false;
    for (String app : apps)
      if (app != null && !app.trim().isEmpty())
        return true;
    return false;
  }
}
