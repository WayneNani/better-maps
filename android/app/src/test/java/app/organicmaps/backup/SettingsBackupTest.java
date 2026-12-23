package app.organicmaps.backup;

import static app.organicmaps.sdk.transit.TransitTestData.itinerary;
import static app.organicmaps.sdk.transit.TransitTestData.leg;
import static app.organicmaps.sdk.transit.TransitTestData.place;
import static app.organicmaps.sdk.transit.TransitTestData.t;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import androidx.annotation.NonNull;
import app.organicmaps.TestStore;
import app.organicmaps.ev.EvPlanOptions;
import app.organicmaps.ev.EvSettings;
import app.organicmaps.ev.EvVehicleProfile;
import app.organicmaps.sdk.transit.TransitItinerary;
import app.organicmaps.sdk.transit.TransitLocation;
import app.organicmaps.sdk.transit.TransitMode;
import app.organicmaps.transit.SavedConnectionsStore;
import app.organicmaps.transit.TransitSettings;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class SettingsBackupTest
{
  private static final TransitLocation HBF = TransitLocation.fromCoordinates(52.525, 13.3694);
  private static final TransitLocation ALEX = TransitLocation.fromCoordinates(52.5219, 13.4132);

  @Rule
  public final TemporaryFolder mFolder = new TemporaryFolder();

  /** One phone. */
  private final class Phone
  {
    final TestStore transit = new TestStore();
    final TestStore evStore = new TestStore();
    final EvSettings ev = new EvSettings(evStore);
    final SavedConnectionsStore connections;
    final SettingsBackup backup;

    Phone(@NonNull String name)
    {
      connections = new SavedConnectionsStore(new File(mFolder.getRoot(), name + ".json"), Runnable::run, Runnable::run,
                                              () -> t("2026-10-25T16:00:00Z"));
      backup = new SettingsBackup(transit, ev, connections);
    }
  }

  private Phone mOld;
  private Phone mNew;

  @Before
  public void setUp()
  {
    mOld = new Phone("old");
    mNew = new Phone("new");
  }

  @NonNull
  private static TransitItinerary train(@NonNull String id)
  {
    return itinerary(id, leg(TransitMode.SUBURBAN)
                             .from(place("Hauptbahnhof").stop("hbf").build())
                             .to(place("Alexanderplatz").stop("alex").build())
                             .times(t("2026-10-25T17:00:00Z"), t("2026-10-25T17:10:00Z"))
                             .line("S5", "eb7405", "ffffff")
                             .build());
  }

  @NonNull
  private static EvVehicleProfile vehicle()
  {
    final EvVehicleProfile vehicle = new EvVehicleProfile();
    vehicle.name = "Mein Auto";
    vehicle.usableCapacityKwh = 60;
    vehicle.consumptionCountry = 14;
    vehicle.consumptionMotorway = 20;
    vehicle.maxAcPowerKw = 11;
    vehicle.setSocket("type2", true);
    return vehicle;
  }

  private void fillOldPhone()
  {
    mOld.connections.save(train("a"), "Zuhause", "Arbeit", HBF, ALEX);
    mOld.connections.save(train("b"), "Arbeit", "Zuhause", ALEX, HBF);
    mOld.ev.setProfile(vehicle());
    mOld.ev.setEnabled(true);
    final EvPlanOptions options = mOld.ev.getOptions();
    options.minArrivalSoc = 23;
    options.priority = EvPlanOptions.PRIORITY_FEWEST_STOPS;
    options.excludedProviders = Collections.singletonList("Teuer");
    mOld.ev.setOptions(options);
    mOld.transit.putString(TransitSettings.KEY_TRANSFER_TIME, lastName(TransitSettings.TransferTime.values()));
    mOld.transit.putString(TransitSettings.KEY_MAX_WALK, "20");
    mOld.transit.putBoolean(TransitSettings.KEY_WHEELCHAIR, true);
    mOld.transit.putStringSet(TransitSettings.KEY_EXCLUDED_MODES,
                              Collections.singleton(TransitSettings.ModeGroup.values()[0].name()));
  }

  @NonNull
  private static String lastName(@NonNull Enum<?>[] values)
  {
    return values[values.length - 1].name();
  }

  @Test
  public void everythingArrivesOnTheNewPhone() throws Exception
  {
    fillOldPhone();
    final SettingsBackup.Content content = SettingsBackup.parse(mOld.backup.export());
    assertEquals(2, content.connections.size());
    assertEquals("Mein Auto", content.vehicle.name);
    // Reading changes nothing yet.
    assertEquals(0, mNew.connections.size());
    assertNull(mNew.ev.getProfile());

    mNew.backup.apply(content);
    assertEquals("Zuhause", mNew.connections.get("a").getFromName());
    assertEquals("S5", mNew.connections.get("b").getItinerary().getLegs().get(0).getLineName());
    assertEquals("Mein Auto", mNew.ev.getProfile().name);
    assertTrue(mNew.ev.isEnabled());
    assertEquals(23, mNew.ev.getOptions().minArrivalSoc, 1e-9);
    assertEquals(EvPlanOptions.PRIORITY_FEWEST_STOPS, mNew.ev.getOptions().priority);
    assertEquals(Collections.singletonList("Teuer"), mNew.ev.getOptions().excludedProviders);
    final TransitSettings old = new TransitSettings(mOld.transit);
    final TransitSettings settings = new TransitSettings(mNew.transit);
    assertEquals(old.getTransferTime(), settings.getTransferTime());
    assertEquals(20, settings.getMaxWalkMinutes());
    assertTrue(settings.isWheelchair());
    assertFalse(settings.isBikeTransport());
    assertTrue(settings.isShownOnMap());
    assertEquals(old.getExcludedModeGroups(), settings.getExcludedModeGroups());
    assertEquals(1, settings.getExcludedModeGroups().size());
  }

  @Test
  public void neitherServersNorConsentsAreExported()
  {
    fillOldPhone();
    mOld.transit.putBoolean(TransitSettings.KEY_ONLINE, true);
    mOld.transit.putString(TransitSettings.KEY_SERVER_URL, "https://motis.example.org/");
    mOld.transit.putString("some_token", "geheim");
    final String text = mOld.backup.export();
    assertFalse(text.contains(TransitSettings.KEY_ONLINE));
    assertFalse(text.contains("example.org"));
    assertFalse(text.contains("token"));
    assertFalse(text.contains("geheim"));
  }

  /** A file from somebody else must not switch on online services or redirect them. */
  @Test
  public void unknownKeysAreIgnored() throws Exception
  {
    mNew.backup.apply(
        SettingsBackup.parse("{\"format\":\"better-maps-settings\",\"version\":1,\"transit\":{\"transit_online\":true,"
                             + "\"transit_server_url\":\"https://evil.example\",\"transit_transfer_time\":\"NONSENSE\","
                             + "\"transit_max_walk\":7,\"transit_bike\":\"yes\"}}"));
    assertFalse(mNew.transit.contains(TransitSettings.KEY_ONLINE));
    assertFalse(mNew.transit.contains(TransitSettings.KEY_SERVER_URL));
    assertFalse(mNew.transit.contains(TransitSettings.KEY_TRANSFER_TIME));
    assertFalse(mNew.transit.contains(TransitSettings.KEY_MAX_WALK));
    assertFalse(new TransitSettings(mNew.transit).isBikeTransport());
  }

  @Test
  public void existingConnectionsStay() throws Exception
  {
    fillOldPhone();
    mNew.connections.save(train("a"), "Mein Name", "Arbeit", HBF, ALEX);
    mNew.backup.apply(SettingsBackup.parse(mOld.backup.export()));
    assertEquals(2, mNew.connections.size());
    assertEquals("Mein Name", mNew.connections.get("a").getFromName());
  }

  @Test
  public void withoutVehicleTheOwnOneStays() throws Exception
  {
    mNew.ev.setProfile(vehicle());
    mNew.backup.apply(SettingsBackup.parse(mOld.backup.export()));
    assertEquals("Mein Auto", mNew.ev.getProfile().name);
  }

  @Test
  public void excludingAllModesIsNotTakenOver() throws Exception
  {
    final Set<String> all = new HashSet<>();
    final StringBuilder json = new StringBuilder();
    for (TransitSettings.ModeGroup group : TransitSettings.ModeGroup.values())
    {
      all.add(group.name());
      json.append(json.length() == 0 ? "" : ",").append('"').append(group.name()).append('"');
    }
    assertFalse(TransitSettings.isValidExclusion(all));
    mNew.backup.apply(SettingsBackup.parse("{\"format\":\"better-maps-settings\",\"version\":1,\"transit\":{\""
                                           + TransitSettings.KEY_EXCLUDED_MODES + "\":[" + json + "]}}"));
    assertFalse(mNew.transit.contains(TransitSettings.KEY_EXCLUDED_MODES));
  }

  @Test
  public void brokenEntriesAreLeftOut() throws Exception
  {
    fillOldPhone();
    final String text = mOld.backup.export().replaceFirst("\"connections\":\\[", "\"connections\":[{},42,null,");
    assertEquals(2, SettingsBackup.parse(text).connections.size());
    // An unusable vehicle.
    final SettingsBackup.Content content = SettingsBackup.parse(
        "{\"format\":\"better-maps-settings\",\"version\":1,\"ev\":{\"vehicle\":{\"name\":\"x\"}}}");
    assertNull(content.vehicle);
    assertTrue(content.isEmpty());
  }

  @Test
  public void otherFilesAreRefused()
  {
    for (String text :
         Arrays.asList("", "null", "[]", "{}", "42", "<kml/>", "{\"format\":\"other\",\"version\":1}",
                       "{\"format\":\"better-maps-settings\"}", "{\"format\":{},\"version\":1}", "{\"format\":"))
      assertProblem(SettingsBackup.Problem.NOT_A_BACKUP, text);
    assertProblem(SettingsBackup.Problem.TOO_NEW, "{\"format\":\"better-maps-settings\",\"version\":2}");
  }

  private static void assertProblem(@NonNull SettingsBackup.Problem problem, @NonNull String text)
  {
    try
    {
      SettingsBackup.parse(text);
      fail("Accepted: " + text);
    }
    catch (SettingsBackup.InvalidBackupException e)
    {
      assertEquals(text, problem, e.problem);
    }
  }

  @Test
  public void hugeFilesAreRefused() throws Exception
  {
    assertEquals("ä", SettingsBackup.read(new ByteArrayInputStream("ä".getBytes(StandardCharsets.UTF_8))));
    try
    {
      SettingsBackup.read(new ByteArrayInputStream(new byte[SettingsBackup.MAX_BYTES + 1]));
      fail("Not limited");
    }
    catch (SettingsBackup.InvalidBackupException e)
    {
      assertEquals(SettingsBackup.Problem.NOT_A_BACKUP, e.problem);
    }
  }
}
