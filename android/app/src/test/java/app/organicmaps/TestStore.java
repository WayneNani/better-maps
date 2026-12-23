package app.organicmaps;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.transit.KeyValueStore;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** In-memory {@link KeyValueStore} for tests of all packages. */
public final class TestStore implements KeyValueStore
{
  public final Map<String, Object> values = new HashMap<>();

  @Override
  public boolean contains(@NonNull String key)
  {
    return values.containsKey(key);
  }

  @Override
  public boolean getBoolean(@NonNull String key, boolean defaultValue)
  {
    return values.get(key) instanceof Boolean b ? b : defaultValue;
  }

  @Nullable
  @Override
  public String getString(@NonNull String key, @Nullable String defaultValue)
  {
    return values.get(key) instanceof String s ? s : defaultValue;
  }

  @SuppressWarnings("unchecked")
  @Nullable
  @Override
  public Set<String> getStringSet(@NonNull String key, @Nullable Set<String> defaultValue)
  {
    return values.get(key) instanceof Set ? (Set<String>) values.get(key) : defaultValue;
  }

  @Override
  public int getInt(@NonNull String key, int defaultValue)
  {
    return values.get(key) instanceof Integer i ? i : defaultValue;
  }

  @Override
  public long getLong(@NonNull String key, long defaultValue)
  {
    return values.get(key) instanceof Long l ? l : defaultValue;
  }

  @Override
  public void putBoolean(@NonNull String key, boolean value)
  {
    values.put(key, value);
  }

  @Override
  public void putString(@NonNull String key, @Nullable String value)
  {
    values.put(key, value);
  }

  @Override
  public void putStringSet(@NonNull String key, @NonNull Set<String> value)
  {
    values.put(key, new HashSet<>(value));
  }

  @Override
  public void putInt(@NonNull String key, int value)
  {
    values.put(key, value);
  }

  @Override
  public void putLong(@NonNull String key, long value)
  {
    values.put(key, value);
  }

  @Override
  public void remove(@NonNull String key)
  {
    values.remove(key);
  }
}
