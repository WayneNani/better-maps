package app.organicmaps.sdk.transit.db;

import static app.organicmaps.sdk.transit.TransitTestData.departure;
import static app.organicmaps.sdk.transit.TransitTestData.departures;
import static app.organicmaps.sdk.transit.TransitTestData.itinerary;
import static app.organicmaps.sdk.transit.TransitTestData.leg;
import static app.organicmaps.sdk.transit.TransitTestData.place;
import static app.organicmaps.sdk.transit.TransitTestData.train;
import static app.organicmaps.sdk.transit.db.DbFixtures.AIRPORT;
import static app.organicmaps.sdk.transit.db.DbFixtures.SIEGBURG;
import static app.organicmaps.sdk.transit.db.DbFixtures.TRIP_ID;
import static app.organicmaps.sdk.transit.db.DbFixtures.at;
import static app.organicmaps.sdk.transit.db.DbFixtures.board;
import static app.organicmaps.sdk.transit.db.DbFixtures.dbDeparture;
import static app.organicmaps.sdk.transit.db.DbFixtures.feedPlace;
import static app.organicmaps.sdk.transit.db.DbFixtures.feedRide;
import static app.organicmaps.sdk.transit.db.DbFixtures.trip523;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import androidx.annotation.NonNull;
import app.organicmaps.sdk.transit.TransitDeparture;
import app.organicmaps.sdk.transit.TransitDepartures;
import app.organicmaps.sdk.transit.TransitItinerary;
import app.organicmaps.sdk.transit.TransitLeg;
import app.organicmaps.sdk.transit.TransitMode;
import app.organicmaps.sdk.transit.TransitPlace;
import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import org.junit.Test;

public class DbOverlayTest
{
  @NonNull
  private static TransitDeparture ice523()
  {
    final TransitPlace place = place("Siegburg/Bonn").at(50.7936, 7.2034).departure(at("05:45"), at("05:45")).track("1", "1").build();
    return train(departure(TransitMode.HIGHSPEED_RAIL, "ICE 523", "Nürnberg Hbf", place, false, false, null),
                 "DB Fernverkehr AG", "523", TRIP_ID);
  }

  @NonNull
  private static TransitDeparture other(@NonNull TransitMode mode, @NonNull String line, @NonNull String agency,
                                        @NonNull String number, @NonNull String hhmm)
  {
    final TransitPlace place = place("Siegburg/Bonn").at(50.7936, 7.2034).departure(at(hhmm), at(hhmm)).build();
    return train(departure(mode, line, "Somewhere", place, false, false, null), agency, number, TRIP_ID);
  }

  private static DbData.Departures dbBoard(@NonNull DbData.Departure... departures)
  {
    return new DbData.Departures(SIEGBURG, board(departures));
  }

  /** The departure board: ICE 523 at 05:45 in Transitous is 06:00 (+2) at DB, platform 2 instead of 1. */
  @Test
  public void departureTakesDbTimetableRealtimeAndPlatform()
  {
    final TransitDeparture ice = ice523();
    final TransitDeparture s19 = other(TransitMode.SUBURBAN, "S19", "DB Regio AG NRW", "32011", "05:52");
    final TransitDeparture nx = other(TransitMode.REGIONAL_RAIL, "RE1", "National Express Rail GmbH", "26841", "05:50");
    final TransitDeparture bus = other(TransitMode.BUS, "529", "RSVG", "529", "05:48");
    final TransitDepartures feed = departures("Siegburg/Bonn", ice, bus, nx, s19);

    final TransitDepartures result = DbOverlay.apply(
        feed, dbBoard(dbDeparture("523", "2026-11-26", at("06:00"), at("06:02"), "1", "2", false),
                      dbDeparture("32011", "2026-11-26", at("05:52"), null, "4", null, true),
                      dbDeparture("26841", "2026-11-26", at("05:50"), at("05:58"), "3", null, false)));

    // Sorted by expected time again: the ICE moved behind the others.
    assertEquals(4, result.getDepartures().size());
    assertSame(bus, result.getDepartures().get(0));
    assertSame(nx, result.getDepartures().get(1)); // National Express is not DB: unchanged
    final TransitDeparture s19After = result.getDepartures().get(2);
    assertTrue(s19After.isCancelled());
    assertEquals(DbOverlay.SOURCE, s19After.getRealtimeSource());

    final TransitDeparture iceAfter = result.getDepartures().get(3);
    assertEquals(DbOverlay.SOURCE, iceAfter.getRealtimeSource());
    assertEquals(at("06:00"), iceAfter.getScheduledDeparture());
    assertEquals(at("06:02"), iceAfter.getDeparture());
    assertEquals(at("05:45"), iceAfter.getPlace().getFeedScheduledDeparture());
    assertEquals(120, iceAfter.getDelaySeconds());
    assertTrue(iceAfter.isRealTime());
    assertEquals("2", iceAfter.getPlace().getTrack());
    assertEquals("1", iceAfter.getPlace().getScheduledTrack());
    assertTrue(iceAfter.getPlace().isTrackChanged());
    assertFalse(iceAfter.isCancelled());
    // The original objects are untouched.
    assertEquals(at("05:45"), ice.getScheduledDeparture());
    assertNull(ice.getRealtimeSource());
  }

  @Test
  public void unchangedDataKeepsObjectsAndNoSource()
  {
    final TransitDeparture ice = ice523();
    final TransitDepartures feed = departures("Siegburg/Bonn", ice);
    // Same time, a platform with sectors ("1 D-G") for the feed's "1": nothing changes.
    final TransitDepartures result =
        DbOverlay.apply(feed, dbBoard(dbDeparture("523", "2026-11-26", at("05:45"), at("05:45"), "1 D-G", null, false)));
    assertSame(feed, result);
  }

  @Test
  public void departureNeedsSameNumberDayAndTime()
  {
    final TransitDepartures feed = departures("Siegburg/Bonn", ice523());
    assertSame(feed, DbOverlay.apply(feed, dbBoard(dbDeparture("525", "2026-11-26", at("06:00"), null, "1", null, true))));
    assertSame(feed, DbOverlay.apply(feed, dbBoard(dbDeparture("523", "2026-11-24", at("06:00"), null, "1", null, true))));
    // DB's time more than 90 minutes away: another train with the number (e.g. the next day's).
    assertSame(feed, DbOverlay.apply(feed, dbBoard(dbDeparture("523", "2026-11-26", at("07:20"), null, "1", null, true))));
    // The closest of two candidates.
    final TransitDepartures result =
        DbOverlay.apply(feed, dbBoard(dbDeparture("523", "2026-11-26", at("07:00"), null, "9", null, false),
                                      dbDeparture("523", "2026-11-26", at("05:50"), null, "7", null, false)));
    assertEquals("7", result.getDepartures().get(0).getPlace().getTrack());
  }

  /** A night train: at the station at 00:14 on the next day; its trip id names the day it started. */
  @Test
  public void departureAfterMidnight()
  {
    final TransitPlace place = place("Köln Hbf").departure(at("23:59").plusSeconds(15 * 60), at("23:59").plusSeconds(15 * 60)).build();
    final TransitDeparture night = train(departure(TransitMode.NIGHT_RAIL, "ICE 22", "Dortmund Hbf", place, false, false, null),
                                         "DB Fernverkehr AG", "22", "20261126_21:42_de-DELFI_1");
    final TransitDepartures feed = departures("Köln Hbf", night);
    final Instant planned = at("23:59").plusSeconds(15 * 60);
    final TransitDepartures result = DbOverlay.apply(
        feed, new DbData.Departures(SIEGBURG, board(dbDeparture("22", "2026-11-26", planned, planned.plusSeconds(300), "2", null, false))));
    assertEquals(300, result.getDepartures().get(0).getDelaySeconds());
    // DB names the following day (trip starting after midnight in GTFS terms): still one day apart.
    final TransitDepartures next = DbOverlay.apply(
        feed, new DbData.Departures(SIEGBURG, board(dbDeparture("22", "2026-11-27", planned, planned.plusSeconds(60), "2", null, false))));
    assertEquals(60, next.getDepartures().get(0).getDelaySeconds());
  }

  @Test
  public void candidates()
  {
    assertTrue(DbOverlay.isCandidate(ice523()));
    assertFalse(DbOverlay.isCandidate(other(TransitMode.REGIONAL_RAIL, "RE1", "National Express Rail GmbH", "26841", "05:50")));
    assertFalse(DbOverlay.isCandidate(other(TransitMode.TRAM, "66", "DB Regio AG", "66", "05:50")));
    // An S-Bahn line without train number cannot be matched.
    final TransitDeparture s = other(TransitMode.SUBURBAN, "S 12", "DB Regio AG NRW", "S 12", "05:50");
    assertFalse(DbOverlay.isCandidate(s));
    assertTrue(DbOverlay.isCandidate(feedRide()));
  }

  /** A ride: times of both ends, platform, cancelled intermediate stop, DB's notice, source. */
  @Test
  public void rideTakesDbRun()
  {
    final TransitLeg feed = feedRide();
    final TransitLeg leg = DbOverlay.apply(feed, trip523(0));
    assertEquals(DbOverlay.SOURCE, leg.getRealtimeSource());
    assertEquals(at("05:30"), leg.getScheduledStartTime());
    assertEquals(at("05:32"), leg.getStartTime());
    assertEquals(at("05:58"), leg.getScheduledEndTime());
    assertEquals(at("06:00"), leg.getEndTime());
    assertEquals(28 * 60, leg.getDurationSeconds());
    assertTrue(leg.isRealTime());
    assertEquals(at("05:15"), leg.getFrom().getFeedScheduledDeparture());
    assertEquals(at("05:43"), leg.getTo().getFeedScheduledArrival());
    // Arrival platform: DB's 1 -> 2 (the feed had 1).
    assertEquals("2", leg.getTo().getTrack());
    assertTrue(leg.getTo().isTrackChanged());
    assertTrue(leg.getIntermediateStops().get(0).isCancelled());
    assertFalse(leg.isCancelled());
    assertTrue(leg.getAlerts().contains("Bauarbeiten: geänderte Fahrzeiten"));
    assertNull(feed.getRealtimeSource());
  }

  @Test
  public void rideWithoutMatchingStopIsUnchanged()
  {
    // A run that does not stop near the ride's start.
    final DbData.Trip far = new DbData.Trip("x", "ICE 523", "523", null, "2026-11-26", false, Collections.emptyList(),
                                            Collections.singletonList(DbFixtures.stop(DbFixtures.FRA_AIRPORT, "06:41", null, "06:43", null, "4", null, false)),
                                            -1);
    final TransitLeg feed = feedRide();
    assertSame(feed, DbOverlay.apply(feed, far));
  }

  @Test
  public void cancelledAtTheBoardingStopCancelsTheRide()
  {
    final TransitLeg feed = DbFixtures.feedRide();
    final DbData.Trip trip = new DbData.Trip(
        "x", "ICE 523", "523", null, "2026-11-26", false, Collections.emptyList(),
        java.util.Arrays.asList(DbFixtures.stop(DbFixtures.KOELN, null, null, "05:15", null, "5", null, true),
                                DbFixtures.stop(SIEGBURG, "05:43", null, "05:45", null, "1", null, false)),
        0);
    final TransitLeg leg = DbOverlay.apply(feed, trip);
    assertTrue(leg.isCancelled());
    assertEquals(DbOverlay.SOURCE, leg.getRealtimeSource());
  }

  /** Köln -> Siegburg with ICE 523, 3 min walk, then the S19 at 05:52 in Siegburg. */
  @NonNull
  private static TransitItinerary connection()
  {
    final TransitLeg walkStart = leg(TransitMode.WALK).from(place("START").build()).to(feedPlace(DbFixtures.KOELN, null, "05:15", "5"))
                                     .times(at("05:05"), at("05:12")).build();
    final TransitLeg ice = feedRide();
    final TransitLeg transfer = leg(TransitMode.WALK).from(feedPlace(SIEGBURG, "05:43", null, null))
                                    .to(feedPlace(SIEGBURG, null, "05:52", "4"))
                                    .times(at("05:43"), at("05:46")).build();
    final TransitLeg s19 = leg(TransitMode.SUBURBAN)
                               .from(feedPlace(SIEGBURG, null, "05:52", "4"))
                               .to(place("Hennef(Sieg)").at(50.776, 7.284).arrival(at("06:00"), at("06:00")).build())
                               .times(at("05:52"), at("06:00"))
                               .line("S19", "000000", "FFFFFF")
                               .train("Regionalverkehr Köln", "32011", "20261126_05:10_de-DELFI_2")
                               .build();
    final TransitLeg walkEnd = leg(TransitMode.WALK).from(place("Hennef(Sieg)").build()).to(place("END").build())
                                   .times(at("06:00"), at("06:04")).build();
    return itinerary("ice-s19", walkStart, ice, transfer, s19, walkEnd);
  }

  @Test
  public void transferMissedWhenTheTrainArrivesLater()
  {
    final TransitItinerary feed = connection();
    final Map<Integer, DbData.Trip> trips = new HashMap<>();
    trips.put(1, trip523(0));
    final TransitItinerary result = DbOverlay.apply(feed, trips);
    // The ICE arrives 06:00, the walk takes 3 min, the S19 left at 05:52.
    assertEquals(TransitLeg.TransferRisk.MISSED, result.getLegs().get(3).getTransferRisk());
    assertEquals(DbOverlay.SOURCE, result.getLegs().get(3).getRealtimeSource());
    // The walk from the start moves with the later departure (05:32 instead of 05:15).
    assertEquals(at("05:29"), result.getLegs().get(0).getEndTime());
    assertEquals(at("05:22"), result.getStartTime());
    // The transfer walk starts at the new arrival.
    assertEquals(at("06:00"), result.getLegs().get(2).getStartTime());
    assertEquals("ice-s19", result.getId());
    assertEquals(feed.getTransfers(), result.getTransfers());
  }

  @Test
  public void transferAtRiskWhenItGetsTight()
  {
    final Map<Integer, DbData.Trip> trips = new HashMap<>();
    // Arrival 05:47 (planned 05:43): 05:47 + 3 min walk -> 2 min left for the S19 at 05:52.
    trips.put(1, trip523(0, "05:43", "05:47"));
    final TransitItinerary result = DbOverlay.apply(connection(), trips);
    assertEquals(TransitLeg.TransferRisk.AT_RISK, result.getLegs().get(3).getTransferRisk());
  }

  @Test
  public void transferFineWhenTheBufferStays()
  {
    final Map<Integer, DbData.Trip> trips = new HashMap<>();
    // Only the platform changes, the arrival stays 05:43.
    trips.put(1, trip523(0, "05:43", "05:43"));
    final TransitItinerary result = DbOverlay.apply(connection(), trips);
    assertEquals(TransitLeg.TransferRisk.NONE, result.getLegs().get(3).getTransferRisk());
    assertEquals(at("06:04"), result.getEndTime());
  }

  @Test
  public void noTripsNoChange()
  {
    final TransitItinerary feed = connection();
    assertSame(feed, DbOverlay.apply(feed, new HashMap<>()));
  }

  @Test
  public void nameSimilarity()
  {
    assertEquals(1.0, DbOverlay.nameSimilarity("Frankfurt (Main) Hauptbahnhof", "Frankfurt(Main)Hbf"), 1e-9);
    assertEquals(1.0, DbOverlay.nameSimilarity("Köln Hbf", "Koeln Hauptbahnhof"), 1e-9);
    assertTrue(DbOverlay.nameSimilarity("Düsseldorf Hbf", "Duisburg Hbf") < 0.5);
    assertEquals(0.0, DbOverlay.nameSimilarity(null, "x"), 1e-9);
  }

  @Test
  public void stopMatchingUsesNameWithoutCoordinates()
  {
    final TransitPlace noCoords = place("Köln/Bonn Flughafen").departure(at("05:46"), at("05:46")).build();
    final int i = DbOverlay.matchStop(noCoords, trip523(0).stops, 0, 4, true);
    assertEquals(1, i);
    assertEquals(AIRPORT.eva, trip523(0).stops.get(i).station.eva);
  }
}
