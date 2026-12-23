package app.organicmaps.backup;

import android.content.Context;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.ev.EvPlanOptions;
import app.organicmaps.ev.EvSettings;
import app.organicmaps.ev.EvVehicleProfile;
import app.organicmaps.transit.ConnectionsState;
import app.organicmaps.transit.KeyValueStore;
import app.organicmaps.transit.SavedConnection;
import app.organicmaps.transit.SavedConnectionsStore;
import app.organicmaps.transit.TransitServices;
import app.organicmaps.transit.TransitSettings;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Export and import of what the backup of the favourites (KMZ) doesn't contain and is tedious to enter again: saved
 * public transport connections, the vehicle of the charging planner and the public transport options. One readable JSON
 * file, written and read only when the user asks for it.
 * <p>
 * Left out on purpose: addresses and access tokens of the user's own servers (a plain file is no place for them; the
 * setup code brings them back) and every consent to online services (a file must not switch them on).
 */
public final class SettingsBackup
{
  public static final String FILE_NAME = "better-maps-daten.json";
  public static final String MIME_TYPE = "application/json";
  static final String FORMAT = "better-maps-settings";
  /** Increase on incompatible changes; newer files are refused. */
  static final int VERSION = 1;
  /** Larger files are refused; 100 connections have about 2 MB. */
  static final int MAX_BYTES = 16 << 20;

  private static final String[] TRANSIT_BOOLEANS = {TransitSettings.KEY_WHEELCHAIR, TransitSettings.KEY_BIKE,
                                                    TransitSettings.KEY_SHOW_ON_MAP};

  /** Why a file can't be imported. */
  public enum Problem
  {
    /** Too large, not JSON or a file of something else. */
    NOT_A_BACKUP,
    /** Written by a newer version of the app. */
    TOO_NEW
  }

  public static final class InvalidBackupException extends Exception
  {
    @NonNull
    public final Problem problem;

    InvalidBackupException(@NonNull Problem problem)
    {
      super(problem.name());
      this.problem = problem;
    }
  }

  /** A read and checked file, not applied yet. */
  public static final class Content
  {
    @NonNull
    public final List<SavedConnection> connections = new ArrayList<>();
    @Nullable
    public EvVehicleProfile vehicle;
    @Nullable
    private JsonObject mEv;
    @Nullable
    private JsonObject mTransit;

    public boolean isEmpty()
    {
      return connections.isEmpty() && vehicle == null && mTransit == null;
    }

    public boolean hasTransitOptions()
    {
      return mTransit != null;
    }
  }

  @NonNull
  private final KeyValueStore mTransit;
  @NonNull
  private final EvSettings mEv;
  @NonNull
  private final SavedConnectionsStore mConnections;

  public SettingsBackup(@NonNull KeyValueStore transit, @NonNull EvSettings ev,
                        @NonNull SavedConnectionsStore connections)
  {
    mTransit = transit;
    mEv = ev;
    mConnections = connections;
  }

  @NonNull
  public static SettingsBackup from(@NonNull Context context)
  {
    return new SettingsBackup(
        KeyValueStore.of(context.getSharedPreferences(TransitSettings.PREFS_NAME, Context.MODE_PRIVATE)),
        EvSettings.from(context), TransitServices.get(context).getSavedConnections());
  }

  @NonNull
  public String export()
  {
    final JsonObject root = new JsonObject();
    root.addProperty("format", FORMAT);
    root.addProperty("version", VERSION);

    final JsonArray connections = new JsonArray();
    for (SavedConnection connection : mConnections.getAll())
      connections.add(SavedConnectionsStore.toJson(connection));
    root.add("connections", connections);

    final EvVehicleProfile vehicle = mEv.getProfile();
    if (vehicle != null)
    {
      final JsonObject ev = new JsonObject();
      ev.add("vehicle", JsonParser.parseString(vehicle.toJson()));
      ev.addProperty("enabled", mEv.isEnabled());
      ev.addProperty("carSoc", mEv.isCarSocEnabled());
      final EvPlanOptions options = mEv.getOptions();
      ev.addProperty("startSoc", options.startSoc);
      ev.addProperty("minArrivalSoc", options.minArrivalSoc);
      ev.addProperty("minStopSoc", options.minStopSoc);
      ev.addProperty("minPowerKw", options.minPowerKw);
      ev.addProperty("priority", options.priority);
      ev.add("preferredProviders", array(options.preferredProviders));
      ev.add("excludedProviders", array(options.excludedProviders));
      ev.add("amenities", array(options.preferredAmenities));
      root.add("ev", ev);
    }

    final TransitSettings settings = new TransitSettings(mTransit);
    final JsonObject transit = new JsonObject();
    transit.addProperty(TransitSettings.KEY_TRANSFER_TIME, settings.getTransferTime().name());
    transit.addProperty(TransitSettings.KEY_WALKING_SPEED, settings.getWalkingSpeed().name());
    transit.addProperty(TransitSettings.KEY_MAX_WALK, settings.getMaxWalkMinutes());
    transit.addProperty(TransitSettings.KEY_DEFAULT_VIEW, settings.getDefaultViewMode().name());
    transit.addProperty(TransitSettings.KEY_WHEELCHAIR, settings.isWheelchair());
    transit.addProperty(TransitSettings.KEY_BIKE, settings.isBikeTransport());
    transit.addProperty(TransitSettings.KEY_SHOW_ON_MAP, settings.isShownOnMap());
    transit.add(TransitSettings.KEY_EXCLUDED_MODES,
                array(TransitSettings.toPreferenceValues(settings.getExcludedModeGroups())));
    root.add("transit", transit);
    return root.toString();
  }

  /** Reads |in| up to the size limit. */
  @NonNull
  public static String read(@NonNull InputStream in) throws IOException, InvalidBackupException
  {
    final ByteArrayOutputStream out = new ByteArrayOutputStream();
    final byte[] buffer = new byte[16384];
    int n;
    while ((n = in.read(buffer)) != -1)
    {
      if (out.size() + n > MAX_BYTES)
        throw new InvalidBackupException(Problem.NOT_A_BACKUP);
      out.write(buffer, 0, n);
    }
    return out.toString(StandardCharsets.UTF_8.name());
  }

  /** Reads a file; broken entries are left out. Changes nothing. */
  @NonNull
  public static Content parse(@NonNull String text) throws InvalidBackupException
  {
    final JsonObject root;
    try
    {
      root = JsonParser.parseString(text).getAsJsonObject();
      if (!FORMAT.equals(root.get("format").getAsString()))
        throw new InvalidBackupException(Problem.NOT_A_BACKUP);
      if (root.get("version").getAsInt() > VERSION)
        throw new InvalidBackupException(Problem.TOO_NEW);
    }
    catch (RuntimeException | StackOverflowError e)
    {
      throw new InvalidBackupException(Problem.NOT_A_BACKUP);
    }

    final Content content = new Content();
    final JsonElement connections = root.get("connections");
    if (connections != null && connections.isJsonArray())
    {
      for (JsonElement element : connections.getAsJsonArray())
      {
        try
        {
          content.connections.add(SavedConnectionsStore.fromJson(element.getAsJsonObject()));
        }
        catch (RuntimeException ignored)
        {
          // Left out, like in the app's own file.
        }
      }
    }
    final JsonElement ev = root.get("ev");
    if (ev != null && ev.isJsonObject() && ev.getAsJsonObject().has("vehicle"))
    {
      final EvVehicleProfile vehicle = EvVehicleProfile.fromJson(ev.getAsJsonObject().get("vehicle").toString());
      if (vehicle != null && vehicle.isValid())
      {
        content.vehicle = vehicle;
        content.mEv = ev.getAsJsonObject();
      }
    }
    final JsonElement transit = root.get("transit");
    if (transit != null && transit.isJsonObject() && transit.getAsJsonObject().size() > 0)
      content.mTransit = transit.getAsJsonObject();
    return content;
  }

  /** Takes over |content|: adds the connections, replaces the vehicle and the options. */
  public void apply(@NonNull Content content)
  {
    mConnections.addAll(content.connections);
    if (content.vehicle != null && content.mEv != null)
    {
      mEv.setProfile(content.vehicle);
      mEv.setEnabled(bool(content.mEv, "enabled", mEv.isEnabled()));
      mEv.setCarSocEnabled(bool(content.mEv, "carSoc", mEv.isCarSocEnabled()));
      final EvPlanOptions options = mEv.getOptions();
      options.startSoc = number(content.mEv, "startSoc", 0, 100, options.startSoc);
      options.minArrivalSoc = number(content.mEv, "minArrivalSoc", 0, 100, options.minArrivalSoc);
      options.minStopSoc = number(content.mEv, "minStopSoc", 0, 100, options.minStopSoc);
      options.minPowerKw = number(content.mEv, "minPowerKw", 0, 1000, options.minPowerKw);
      final String priority = string(content.mEv, "priority");
      if (EvPlanOptions.PRIORITY_FASTEST.equals(priority) || EvPlanOptions.PRIORITY_FEWEST_STOPS.equals(priority)
          || EvPlanOptions.PRIORITY_LONG_BREAKS.equals(priority))
        options.priority = priority;
      options.preferredProviders = strings(content.mEv, "preferredProviders");
      options.excludedProviders = strings(content.mEv, "excludedProviders");
      options.preferredAmenities = strings(content.mEv, "amenities");
      mEv.setOptions(options);
    }
    if (content.mTransit != null)
      applyTransit(content.mTransit);
  }

  private void applyTransit(@NonNull JsonObject json)
  {
    putEnum(json, TransitSettings.KEY_TRANSFER_TIME, TransitSettings.TransferTime.class);
    putEnum(json, TransitSettings.KEY_WALKING_SPEED, TransitSettings.WalkingSpeed.class);
    putEnum(json, TransitSettings.KEY_DEFAULT_VIEW, ConnectionsState.ViewMode.class);
    final int maxWalk = (int) number(json, TransitSettings.KEY_MAX_WALK, 1, 120, 0);
    for (int offered : TransitSettings.MAX_WALK_MINUTES)
      if (offered == maxWalk)
        mTransit.putString(TransitSettings.KEY_MAX_WALK, Integer.toString(maxWalk));
    for (String key : TRANSIT_BOOLEANS)
      if (json.has(key))
        mTransit.putBoolean(key, bool(json, key, TransitSettings.KEY_SHOW_ON_MAP.equals(key)));
    final Set<String> known = new HashSet<>();
    for (TransitSettings.ModeGroup group : TransitSettings.ModeGroup.values())
      known.add(group.name());
    final Set<String> excluded = new HashSet<>(strings(json, TransitSettings.KEY_EXCLUDED_MODES));
    excluded.retainAll(known);
    if (json.has(TransitSettings.KEY_EXCLUDED_MODES) && TransitSettings.isValidExclusion(excluded))
      mTransit.putStringSet(TransitSettings.KEY_EXCLUDED_MODES, excluded);
  }

  private <E extends Enum<E>> void putEnum(@NonNull JsonObject json, @NonNull String key, @NonNull Class<E> type)
  {
    final String value = string(json, key);
    if (value == null)
      return;
    for (E constant : type.getEnumConstants())
      if (constant.name().equals(value))
        mTransit.putString(key, value);
  }

  @NonNull
  private static JsonArray array(@NonNull Iterable<String> values)
  {
    final JsonArray result = new JsonArray();
    for (String value : values)
      result.add(value);
    return result;
  }

  @Nullable
  private static String string(@NonNull JsonObject json, @NonNull String key)
  {
    final JsonElement e = json.get(key);
    return e != null && e.isJsonPrimitive() ? e.getAsString() : null;
  }

  private static boolean bool(@NonNull JsonObject json, @NonNull String key, boolean fallback)
  {
    final JsonElement e = json.get(key);
    return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isBoolean() ? e.getAsBoolean() : fallback;
  }

  private static double number(@NonNull JsonObject json, @NonNull String key, double min, double max, double fallback)
  {
    final JsonElement e = json.get(key);
    if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber())
      return fallback;
    try
    {
      final double value = e.getAsDouble();
      return value >= min && value <= max ? value : fallback;
    }
    catch (NumberFormatException ignored)
    {
      return fallback;
    }
  }

  @NonNull
  private static List<String> strings(@NonNull JsonObject json, @NonNull String key)
  {
    final List<String> result = new ArrayList<>();
    final JsonElement e = json.get(key);
    if (e != null && e.isJsonArray())
      for (JsonElement item : e.getAsJsonArray())
        // The settings store lists separated by commas.
        if (item.isJsonPrimitive() && !item.getAsString().isEmpty() && item.getAsString().indexOf(',') < 0)
          result.add(item.getAsString());
    return result;
  }
}
