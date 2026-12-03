package app.organicmaps.sdk.transit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import app.organicmaps.sdk.motis.model.Plan200Response;
import app.organicmaps.sdk.transit.db.DbData;
import app.organicmaps.sdk.transit.db.DbOverlay;
import app.organicmaps.sdk.transit.db.DbTrain;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.time.Instant;
import java.util.Collections;
import org.junit.Test;

/**
 * The whole path with recorded shapes: a MOTIS plan (Transitous, DELFI) with ICE 523 Köln -> Siegburg/Bonn and the
 * S19 there, and the answer of services/db-overlay for ICE 523 on 2026-11-26.
 */
public class DbOverlayMotisTest
{
  @Test
  public void ice523FromMotisGetsDbRunAndMissesTheS19() throws IOException
  {
    final TransitPlan plan = MotisMapper.toPlan(Plan200Response.fromJson(Fixtures.read("plan_ice523_siegburg.json")));
    final TransitItinerary feed = plan.getItineraries().get(0);
    final TransitLeg ice = feed.getLegs().get(1);
    assertTrue(DbOverlay.isCandidate(ice));
    assertEquals("523", DbTrain.of(ice).getNumber());
    assertEquals("ICE", DbTrain.of(ice).getCategory());
    assertEquals("2026-11-26", DbTrain.serviceDate(ice.getTripId()));
    assertTrue(DbOverlay.isCandidate(feed.getLegs().get(3)));
    assertEquals("32011", DbTrain.of(feed.getLegs().get(3)).getNumber());

    final DbData.Trip trip = DbData.tripFromJson(JsonParser.parseString(Fixtures.read("db_trip_ice523.json")).getAsJsonObject());
    final TransitItinerary result = DbOverlay.apply(feed, Collections.singletonMap(1, trip));

    final TransitLeg after = result.getLegs().get(1);
    assertEquals("DB", after.getRealtimeSource());
    assertEquals(Instant.parse("2026-11-26T04:30:00Z"), after.getScheduledStartTime());
    assertEquals(Instant.parse("2026-11-26T04:32:00Z"), after.getStartTime());
    assertEquals(Instant.parse("2026-11-26T05:00:00Z"), after.getEndTime());
    assertEquals(Instant.parse("2026-11-26T04:15:00Z"), after.getFrom().getFeedScheduledDeparture());
    assertEquals("2", after.getTo().getTrack());
    assertTrue(after.getIntermediateStops().get(0).isCancelled());
    assertFalse(after.isCancelled());
    assertEquals(TransitLeg.TransferRisk.MISSED, result.getLegs().get(3).getTransferRisk());
    assertNull(result.getLegs().get(4).getRealtimeSource());
    // The walk to Köln Hbf moves with the later departure.
    assertEquals(Instant.parse("2026-11-26T04:25:00Z"), result.getStartTime());
  }

  @Test
  public void departuresAtSiegburgFromMotisGetDbBoard() throws IOException
  {
    final TransitDepartures feed =
        MotisMapper.toDepartures(app.organicmaps.sdk.motis.model.Stoptimes200Response.fromJson(Fixtures.read("stoptimes_siegburg.json")));
    assertEquals(3, feed.getDepartures().size());
    assertEquals("523", feed.getDepartures().get(1).getTripShortName());
    final DbData.Departures board =
        DbData.departuresFromJson(JsonParser.parseString(Fixtures.read("db_departures_siegburg.json")).getAsJsonObject());
    final TransitDepartures result = DbOverlay.apply(feed, board);
    // Bus 529 (not DB) unchanged and first; S19 cancelled; ICE 523 at 06:02 (planned 06:00, 05:45 in the feed).
    assertEquals("529", result.getDepartures().get(0).getLineName());
    assertNull(result.getDepartures().get(0).getRealtimeSource());
    assertTrue(result.getDepartures().get(1).isCancelled());
    final TransitDeparture ice = result.getDepartures().get(2);
    assertEquals(Instant.parse("2026-11-26T05:02:00Z"), ice.getDeparture());
    assertEquals(Instant.parse("2026-11-26T04:45:00Z"), ice.getPlace().getFeedScheduledDeparture());
    assertEquals("2", ice.getPlace().getTrack());
  }
}
