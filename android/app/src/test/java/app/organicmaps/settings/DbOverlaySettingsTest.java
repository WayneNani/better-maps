package app.organicmaps.settings;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.transit.KeyValueStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.junit.Test;

public class DbOverlaySettingsTest
{
  private static final String TOKEN = "ZGItb3ZlcmxheS10b2tlbi0wMTIzNDU2Nzg5YWJjZGVm";

  private static final class Store implements KeyValueStore
  {
    final Map<String, Object> mValues = new HashMap<>();

    @Override
    public boolean contains(@NonNull String key)
    {
      return mValues.containsKey(key);
    }

    @Override
    public boolean getBoolean(@NonNull String key, boolean defaultValue)
    {
      final Object v = mValues.get(key);
      return v instanceof Boolean ? (Boolean) v : defaultValue;
    }

    @Nullable
    @Override
    public String getString(@NonNull String key, @Nullable String defaultValue)
    {
      final Object v = mValues.get(key);
      return v instanceof String ? (String) v : defaultValue;
    }

    @Nullable
    @Override
    public Set<String> getStringSet(@NonNull String key, @Nullable Set<String> defaultValue)
    {
      return defaultValue;
    }

    @Override
    public int getInt(@NonNull String key, int defaultValue)
    {
      return defaultValue;
    }

    @Override
    public long getLong(@NonNull String key, long defaultValue)
    {
      return defaultValue;
    }

    @Override
    public void putBoolean(@NonNull String key, boolean value)
    {
      mValues.put(key, value);
    }

    @Override
    public void putString(@NonNull String key, @Nullable String value)
    {
      mValues.put(key, value);
    }

    @Override
    public void putInt(@NonNull String key, int value)
    {
      mValues.put(key, value);
    }

    @Override
    public void putLong(@NonNull String key, long value)
    {
      mValues.put(key, value);
    }

    @Override
    public void remove(@NonNull String key)
    {
      mValues.remove(key);
    }
  }

  @Test
  public void offByDefault()
  {
    final DbOverlaySettings settings = new DbOverlaySettings(new Store());
    assertFalse(settings.isEnabled());
    assertFalse(settings.isConfigured());
    assertFalse(settings.isActive());
    assertEquals("", settings.getUrl());
    assertEquals("", settings.getToken());
  }

  @Test
  public void activeWithSwitchUrlAndToken()
  {
    final DbOverlaySettings settings = new DbOverlaySettings(new Store());
    settings.setUrl("https://maps.example.org/db ");
    assertTrue(settings.setToken(" " + TOKEN + " ", settings.getUrl()));
    assertTrue(settings.isConfigured());
    assertFalse(settings.isActive());
    settings.setEnabled(true);
    assertTrue(settings.isActive());
    assertEquals("https://maps.example.org/db", settings.getUrl());
    assertEquals(TOKEN, settings.getToken());
    assertEquals("https://maps.example.org:443", settings.getTokenOrigin());
  }

  @Test
  public void httpOnlyForLocalAddresses()
  {
    final DbOverlaySettings settings = new DbOverlaySettings(new Store());
    settings.setEnabled(true);
    settings.setUrl("http://10.0.2.2:18500");
    assertTrue(settings.setToken(TOKEN, settings.getUrl()));
    assertTrue(settings.isActive());

    // A public host over plain http never gets the token.
    settings.setUrl("http://maps.example.org/db");
    assertFalse(settings.isActive());
    assertFalse(settings.setToken(TOKEN, settings.getUrl()));
    assertEquals("", settings.getToken());
  }

  @Test
  public void tokenIsBoundToTheOrigin()
  {
    final Store store = new Store();
    final DbOverlaySettings settings = new DbOverlaySettings(store);
    settings.setEnabled(true);
    settings.setUrl("https://maps.example.org/db");
    settings.setToken(TOKEN, settings.getUrl());
    // Another path on the same host keeps the token.
    assertFalse(settings.setUrl("https://maps.example.org/db2/"));
    assertTrue(settings.isActive());
    // Another host drops it.
    assertTrue(settings.setUrl("https://evil.example.com/db"));
    assertFalse(settings.hasToken());
    assertFalse(store.contains(DbOverlaySettings.KEY_TOKEN));
    assertFalse(settings.isActive());
  }

  @Test
  public void tokenStoredForAnotherOriginIsNotSent()
  {
    // E.g. the address was changed without the settings screen.
    final Store store = new Store();
    final DbOverlaySettings settings = new DbOverlaySettings(store);
    settings.setUrl("https://maps.example.org/db");
    settings.setToken(TOKEN, settings.getUrl());
    store.putString(DbOverlaySettings.KEY_URL, "https://other.example.org/db");
    assertEquals("", settings.getToken());
    assertFalse(settings.isConfigured());
  }

  @Test
  public void emptyTokenClears()
  {
    final DbOverlaySettings settings = new DbOverlaySettings(new Store());
    settings.setUrl("https://maps.example.org/db");
    settings.setToken(TOKEN, settings.getUrl());
    assertTrue(settings.setToken("  ", settings.getUrl()));
    assertFalse(settings.hasToken());
    assertEquals("", settings.getTokenOrigin());
  }

  @NonNull
  private static String readRes(@NonNull String path) throws IOException
  {
    for (String base : new String[] {"src/main/res/", "app/src/main/res/", "android/app/src/main/res/"})
    {
      final Path p = Paths.get(base + path);
      if (Files.exists(p))
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }
    throw new IOException("not found: " + path + " (working directory " + Paths.get("").toAbsolutePath() + ")");
  }

  @Test
  public void tokenIsNotBackedUpAndThePreferenceKeepsNoCopy() throws IOException
  {
    for (String file : new String[] {"xml/backup_content.xml", "xml/backup_content_v31.xml"})
    {
      final String xml = readRes(file);
      assertFalse(file, xml.contains("sharedpref"));
      assertFalse(file, xml.contains(DbOverlaySettings.PREFS_NAME));
    }
    final String prefs = readRes("xml/prefs_db_overlay.xml");
    final int token = prefs.indexOf("android:key=\"" + DbOverlaySettings.KEY_TOKEN + "\"");
    assertTrue(token > 0);
    final String element = prefs.substring(prefs.lastIndexOf('<', token), prefs.indexOf("/>", token));
    assertTrue(element, element.contains("android:persistent=\"false\""));
    // Off by default.
    assertTrue(prefs.contains("android:key=\"" + DbOverlaySettings.KEY_ENABLED + "\"\n    android:defaultValue=\"false\""));
  }
}
