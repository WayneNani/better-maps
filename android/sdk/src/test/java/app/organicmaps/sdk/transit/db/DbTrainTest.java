package app.organicmaps.sdk.transit.db;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import app.organicmaps.sdk.transit.TransitMode;
import org.junit.Test;

public class DbTrainTest
{
  private static void assertTrain(String name, String category, String number)
  {
    final DbTrain t = DbTrain.parse(name);
    assertEquals(name + " category", category, t.getCategory());
    assertEquals(name + " number", number, t.getNumber());
  }

  @Test
  public void parsesTrainNames()
  {
    assertTrain("ICE 523", "ICE", "523");
    assertTrain("ICE523", "ICE", "523");
    assertTrain("  IC   2013 ", "IC", "2013");
    assertTrain("RE 5 (10512)", "RE", "10512");
    assertTrain("RE5 (010512)", "RE", "10512");
    assertTrain("S 12", "S", null);
    assertTrain("S12", "S", null);
    assertTrain("RB 82", "RB", null);
    assertTrain("10512", null, "10512");
    assertTrain("03128", null, "3128");
    assertTrain("NJ 40421", "NJ", "40421");
    assertTrain("ec 9", "EC", "9");
    assertTrain("ICE 1234567", "ICE", null);
    assertTrain("", null, null);
    assertTrain(null, null, null);
  }

  @Test
  public void trainOfFeedNames()
  {
    // DELFI: trip short name is the train number, the display name the line.
    DbTrain t = DbTrain.of("523", "ICE 523", "ICE");
    assertEquals("ICE", t.getCategory());
    assertEquals("523", t.getNumber());
    t = DbTrain.of("10512", "RE5", "RE5");
    assertEquals("RE", t.getCategory());
    assertEquals("10512", t.getNumber());
    t = DbTrain.of("03128", "RE2", "RE2");
    assertEquals("3128", t.getNumber());
    // Without a trip short name the display name must carry the number.
    t = DbTrain.of(null, "ICE 523", null);
    assertEquals("523", t.getNumber());
    t = DbTrain.of(null, "S 12", "S 12");
    assertNull(t.getNumber());
    t = DbTrain.of(null, null, null);
    assertNull(t.getNumber());
  }

  @Test
  public void normalizeNumber()
  {
    assertEquals("523", DbTrain.normalizeNumber(" 0523 "));
    assertEquals("0", DbTrain.normalizeNumber("000"));
    assertNull(DbTrain.normalizeNumber("12a"));
    assertNull(DbTrain.normalizeNumber("1234567"));
    assertNull(DbTrain.normalizeNumber(""));
    assertNull(DbTrain.normalizeNumber(null));
  }

  @Test
  public void serviceDateOfMotisTripId()
  {
    assertEquals("2026-11-26", DbTrain.serviceDate("20261126_03:47_de-DELFI_3490175978"));
    assertEquals("2026-10-25", DbTrain.serviceDate("20261025_17:41_de-VBB_295946174"));
    assertNull(DbTrain.serviceDate("20261131_03:47_x"));
    assertNull(DbTrain.serviceDate("ice-1022"));
    assertNull(DbTrain.serviceDate(null));
  }

  @Test
  public void datesAcrossMidnight()
  {
    assertTrue(DbTrain.datesClose("2026-11-26", "2026-11-26"));
    assertTrue(DbTrain.datesClose("2026-11-26", "2026-11-27"));
    assertTrue(DbTrain.datesClose("2026-12-31", "2027-01-01"));
    assertFalse(DbTrain.datesClose("2026-11-26", "2026-11-28"));
    assertTrue(DbTrain.datesClose(null, "2026-11-28"));
    assertTrue(DbTrain.datesClose("garbage", "2026-11-28"));
  }

  @Test
  public void dbAgencies()
  {
    assertTrue(DbTrain.isDbRail("DB Fernverkehr AG", TransitMode.HIGHSPEED_RAIL));
    assertTrue(DbTrain.isDbRail("DB Regio AG NRW", TransitMode.REGIONAL_RAIL));
    assertTrue(DbTrain.isDbRail("DB RegioNetz Verkehrs GmbH", TransitMode.REGIONAL_FAST_RAIL));
    assertTrue(DbTrain.isDbRail("S-Bahn Berlin GmbH", TransitMode.SUBURBAN));
    assertTrue(DbTrain.isDbRail("DB", TransitMode.LONG_DISTANCE));
    assertFalse(DbTrain.isDbRail("National Express Rail GmbH", TransitMode.REGIONAL_RAIL));
    assertFalse(DbTrain.isDbRail("DBUS Dresdner Busbetriebe", TransitMode.REGIONAL_RAIL));
    assertFalse(DbTrain.isDbRail("DB Regio Bus", TransitMode.BUS));
    assertFalse(DbTrain.isDbRail(null, TransitMode.RAIL));
  }
}
