package app.organicmaps.search.online;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import app.organicmaps.sdk.search.online.PhotonConfig;
import app.organicmaps.sdk.search.online.PhotonSearchProvider;
import org.junit.Test;

public class OnlineSearchSettingsTest
{
  @Test
  public void defaultServer()
  {
    final OnlineSearchSettings settings = new OnlineSearchSettings(new MapStore());
    assertEquals("https://photon.komoot.io", settings.getServerUrl());
    assertTrue(settings.isDefaultServer());
  }

  @Test
  public void ownServer()
  {
    final OnlineSearchSettings settings = new OnlineSearchSettings(
        new MapStore().with(OnlineSearchSettings.KEY_SERVER_URL, " http://192.168.1.5:2322/api/ "));
    assertEquals("http://192.168.1.5:2322", settings.getServerUrl());
    assertFalse(settings.isDefaultServer());
  }

  @Test
  public void invalidServerFallsBackToDefault()
  {
    for (String url : new String[] {"", "  ", "photon.example.org", "ftp://example.org", "https://", "https:///x",
                                    "https://exa mple.org"})
    {
      final OnlineSearchSettings settings =
          new OnlineSearchSettings(new MapStore().with(OnlineSearchSettings.KEY_SERVER_URL, url));
      assertEquals(url, "https://photon.komoot.io", settings.getServerUrl());
    }
  }

  @Test
  public void validation()
  {
    assertTrue(OnlineSearchSettings.isValidServerUrl("https://photon.example.org"));
    assertTrue(OnlineSearchSettings.isValidServerUrl("HTTP://localhost:2322"));
    assertFalse(OnlineSearchSettings.isValidServerUrl(null));
    assertFalse(OnlineSearchSettings.isValidServerUrl("localhost:2322"));
  }

  /** Such a value used to pass the check and crashed the search when the provider was created. */
  @Test
  public void impossiblePortNeitherAcceptedNorUsed()
  {
    for (String url : new String[] {"https://photon.example.org:99999", "https://photon.example.org:0"})
    {
      assertFalse(url, OnlineSearchSettings.isValidServerUrl(url));
      final OnlineSearchSettings settings =
          new OnlineSearchSettings(new MapStore().with(OnlineSearchSettings.KEY_SERVER_URL, url));
      assertEquals("https://photon.komoot.io", settings.getServerUrl());
    }
  }

  @Test
  public void anyStoredValueGivesAProvider()
  {
    for (String url : new String[] {"https://photon.example.org:99999", "HTTPS://Photon.example.org/", "https://a..b",
                                    "https://photon.example.org/api", "http://photon.example.org", "https://[::1",
                                    "https://photon_1.example.org", "https://%zz", "https://\u0000", "x"})
    {
      final OnlineSearchSettings settings =
          new OnlineSearchSettings(new MapStore().with(OnlineSearchSettings.KEY_SERVER_URL, url));
      new PhotonSearchProvider(PhotonConfig.builder("test/1.0").setBaseUrl(settings.getServerUrl()).build(),
                               Runnable::run);
    }
  }

  @Test
  public void plainHttpOnlyForLocalAddresses()
  {
    assertFalse(OnlineSearchSettings.isValidServerUrl("http://photon.example.org"));
    assertTrue(OnlineSearchSettings.isValidServerUrl("http://10.0.2.2:2322"));
    // A value stored by an earlier version keeps its server, but goes over https.
    assertEquals("https://photon.example.org/x",
                 new OnlineSearchSettings(
                     new MapStore().with(OnlineSearchSettings.KEY_SERVER_URL, "http://photon.example.org:80/x/"))
                     .getServerUrl());
  }

  @Test
  public void normalization()
  {
    assertEquals("https://example.org/photon",
                 OnlineSearchSettings.normalizeServerUrl("https://example.org/photon/api//"));
    assertEquals("https://example.org", OnlineSearchSettings.normalizeServerUrl("https://example.org///"));
  }
}
