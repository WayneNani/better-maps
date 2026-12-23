package app.organicmaps.maplayer;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class TrafficSourcesTest
{
  private static final String[] NO_APPS = {};

  @Test
  public void nothingConfigured()
  {
    assertFalse(TrafficSources.isConfigured(false, "", NO_APPS, false));
    assertFalse(TrafficSources.isConfigured(false, "https://traff.example", null, false));
    // Switched on, but without an address; apps are stored as a joined string, so "none" may be one empty name.
    assertFalse(TrafficSources.isConfigured(true, " ", new String[] {""}, false));
    assertFalse(TrafficSources.isConfigured(true, null, NO_APPS, false));
  }

  @Test
  public void anySourceIsEnough()
  {
    assertTrue(TrafficSources.isConfigured(true, "https://traff.example", NO_APPS, false));
    assertTrue(TrafficSources.isConfigured(false, "", new String[] {"org.example.traff"}, false));
    assertTrue(TrafficSources.isConfigured(false, "", NO_APPS, true));
  }
}
