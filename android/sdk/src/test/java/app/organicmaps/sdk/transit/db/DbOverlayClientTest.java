package app.organicmaps.sdk.transit.db;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import androidx.annotation.NonNull;
import app.organicmaps.sdk.util.concurrency.AsyncResult;
import java.io.IOException;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** Requests, answers and errors of {@link DbOverlayClient} against a local mock of services/db-overlay. */
public class DbOverlayClientTest
{
  private static final Executor DIRECT = Runnable::run;
  private static final String TOKEN = "device-token-0123456789abcdef";
  private static final String UA = "better-maps/test";
  private static final DbOverlayApi.StopQuery SIEGBURG = new DbOverlayApi.StopQuery("Siegburg/Bonn", 50.7936, 7.2034);

  /** The answer of the server for ICE 523 (services/db-overlay, synthetic fixture of the 2026-11-26 case). */
  static final String TRIP_523 = "{\"trip\":{\"id\":\"2|#VN#1#DA#261126#ZE#523#\",\"line\":\"ICE 523\",\"category\":\"ICE\","
                               + "\"number\":\"523\",\"direction\":\"Nürnberg Hbf\",\"operator\":\"DB Fernverkehr AG\","
                               + "\"date\":\"2026-11-26\",\"remarks\":[\"Bauarbeiten Wegen Bauarbeiten geänderte Fahrzeiten\"],"
                               + "\"stops\":["
                               + stop("Köln Hbf", "8000207", 50.94282, 6.959197, "05:12", "05:14", "05:30", "05:32", "5", null, false)
                               + "," + stop("Köln/Bonn Flughafen", "8003330", 50.878968, 7.122224, "05:45", null, "05:46", null, "Fern 1", null, true)
                               + "," + stop("Siegburg/Bonn", "8005556", 50.794052, 7.202616, "05:58", "06:00", "06:00", "06:02", "1", "2", false)
                               + "," + stop("Frankfurt(M) Flughafen Fernbf", "8070003", 50.052925, 8.569776, "06:41", "06:43", "06:43", "06:45", "Fern 4", null, false)
                               + "," + stop("Nürnberg Hbf", "8000284", 49.445616, 11.082989, "09:16", "09:18", null, null, "8", null, false)
                               + "]},\"stationStop\":2,\"source\":\"DB Navigator (inoffiziell)\"}";

  static final String DEPARTURES_SIEGBURG =
      "{\"station\":{\"eva\":\"8005556\",\"name\":\"Siegburg/Bonn\",\"lat\":50.794052,\"lon\":7.202616},"
      + "\"departures\":[{\"tripId\":\"2|#VN#1#DA#261126#ZE#32011#\",\"line\":\"S19\",\"category\":\"S\",\"number\":\"32011\","
      + "\"product\":\"SBAHN\",\"direction\":\"Düren\",\"date\":\"2026-11-26\",\"stop\":{\"eva\":\"8005556\",\"name\":\"Siegburg/Bonn\"},"
      + "\"plannedTime\":\"2026-11-26T05:52:00+01:00\",\"plannedPlatform\":\"4\",\"cancelled\":true,\"remarks\":[\"Halt entfällt\"]},"
      + "{\"tripId\":\"2|#VN#1#DA#261126#ZE#523#\",\"line\":\"ICE 523\",\"category\":\"ICE\",\"number\":\"523\",\"product\":\"ICE\","
      + "\"direction\":\"Nürnberg Hbf\",\"date\":\"2026-11-26\",\"stop\":{\"eva\":\"8005556\",\"name\":\"Siegburg/Bonn\"},"
      + "\"plannedTime\":\"2026-11-26T06:00:00+01:00\",\"time\":\"2026-11-26T06:02:00+01:00\",\"plannedPlatform\":\"1\","
      + "\"platform\":\"2\",\"remarks\":[\"Abweichende Abfahrtszeit\"]}],\"source\":\"DB Navigator (inoffiziell)\"}";

  static String stop(String name, String eva, double lat, double lon, String pa, String a, String pd, String d,
                     String pl, String rpl, boolean cancelled)
  {
    final StringBuilder sb = new StringBuilder("{\"station\":{\"eva\":\"" + eva + "\",\"name\":\"" + name + "\",\"lat\":" + lat
                                               + ",\"lon\":" + lon + "}");
    if (pa != null)
      sb.append(",\"plannedArrival\":\"2026-11-26T").append(pa).append(":00+01:00\"");
    if (a != null)
      sb.append(",\"arrival\":\"2026-11-26T").append(a).append(":00+01:00\"");
    if (pd != null)
      sb.append(",\"plannedDeparture\":\"2026-11-26T").append(pd).append(":00+01:00\"");
    if (d != null)
      sb.append(",\"departure\":\"2026-11-26T").append(d).append(":00+01:00\"");
    sb.append(",\"plannedPlatform\":\"").append(pl).append('"');
    if (rpl != null)
      sb.append(",\"platform\":\"").append(rpl).append('"');
    if (cancelled)
      sb.append(",\"cancelled\":true");
    return sb.append('}').toString();
  }

  private MockWebServer mServer;
  private DbOverlayClient mClient;

  @Before
  public void setUp() throws IOException
  {
    mServer = new MockWebServer();
    mServer.start();
    // A path prefix like behind the reverse proxy (https://maps.example.org/db).
    mClient = new DbOverlayClient(mServer.url("/db/").toString(), TOKEN, UA, DIRECT, new OkHttpClient.Builder());
  }

  @After
  public void tearDown() throws IOException
  {
    mServer.shutdown();
  }

  private void enqueue(int code, String body)
  {
    mServer.enqueue(new MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body));
  }

  @NonNull
  static <T> T await(@NonNull AsyncResult<T> result) throws InterruptedException
  {
    final CountDownLatch done = new CountDownLatch(1);
    final AtomicReference<T> value = new AtomicReference<>();
    final AtomicReference<Throwable> error = new AtomicReference<>();
    result.onSuccess(v -> {
      value.set(v);
      done.countDown();
    });
    result.onFailure(e -> {
      error.set(e);
      done.countDown();
    });
    assertTrue("no answer", done.await(10, TimeUnit.SECONDS));
    if (error.get() != null)
      throw new AssertionError(error.get());
    return value.get();
  }

  @NonNull
  static DbOverlayException awaitError(@NonNull AsyncResult<?> result) throws InterruptedException
  {
    final CountDownLatch done = new CountDownLatch(1);
    final AtomicReference<Throwable> error = new AtomicReference<>();
    result.onSuccess(v -> done.countDown());
    result.onFailure(e -> {
      error.set(e);
      done.countDown();
    });
    assertTrue("no answer", done.await(10, TimeUnit.SECONDS));
    assertTrue("expected a DbOverlayException: " + error.get(), error.get() instanceof DbOverlayException);
    return (DbOverlayException) error.get();
  }

  @Test
  public void tripRequestAndAnswer() throws Exception
  {
    enqueue(200, TRIP_523);
    final DbData.Trip trip = await(
        mClient.trip("523", "ICE", "2026-11-26", Instant.parse("2026-11-26T04:45:00Z"), SIEGBURG).result());
    final RecordedRequest request = mServer.takeRequest(5, TimeUnit.SECONDS);
    assertNotNull(request);
    assertEquals("GET", request.getMethod());
    assertEquals("Bearer " + TOKEN, request.getHeader("Authorization"));
    assertEquals(UA, request.getHeader("User-Agent"));
    final HttpUrl url = request.getRequestUrl();
    assertEquals("/db/v1/trip", url.encodedPath());
    assertEquals("523", url.queryParameter("number"));
    assertEquals("ICE", url.queryParameter("category"));
    assertEquals("2026-11-26", url.queryParameter("date"));
    assertEquals("2026-11-26T04:45Z", url.queryParameter("time"));
    assertEquals("Siegburg/Bonn", url.queryParameter("name"));
    assertEquals("50.79360", url.queryParameter("lat"));
    assertEquals("7.20340", url.queryParameter("lon"));

    assertEquals("ICE 523", trip.line);
    assertEquals("523", trip.number);
    assertEquals("DB Fernverkehr AG", trip.operator);
    assertEquals(2, trip.stationStop);
    assertEquals(5, trip.stops.size());
    final DbData.Stop siegburg = trip.stops.get(2);
    assertEquals("8005556", siegburg.station.eva);
    assertEquals(Instant.parse("2026-11-26T05:00:00Z"), siegburg.plannedDeparture);
    assertEquals(Instant.parse("2026-11-26T05:02:00Z"), siegburg.departure);
    assertEquals("1", siegburg.plannedPlatform);
    assertEquals("2", siegburg.platform);
    assertTrue(trip.stops.get(1).cancelled);
    assertNull(trip.stops.get(4).plannedDeparture);
    assertEquals(1, trip.remarks.size());
  }

  @Test
  public void departuresRequestAndAnswer() throws Exception
  {
    enqueue(200, DEPARTURES_SIEGBURG);
    final DbData.Departures deps =
        await(mClient.departures(SIEGBURG, Instant.parse("2026-11-26T04:35:00Z"), 90).result());
    final HttpUrl url = mServer.takeRequest(5, TimeUnit.SECONDS).getRequestUrl();
    assertEquals("/db/v1/departures", url.encodedPath());
    assertEquals("60", url.queryParameter("duration"));
    assertEquals("2026-11-26T04:35Z", url.queryParameter("when"));
    assertEquals("8005556", deps.station.eva);
    assertEquals(2, deps.departures.size());
    final DbData.Departure s19 = deps.departures.get(0);
    assertTrue(s19.cancelled);
    assertNull(s19.time);
    final DbData.Departure ice = deps.departures.get(1);
    assertEquals("523", ice.number);
    assertEquals("2026-11-26", ice.date);
    assertEquals(Instant.parse("2026-11-26T05:02:00Z"), ice.time);
    assertEquals("2", ice.platform);
  }

  @Test
  public void errorsAreClassified() throws Exception
  {
    enqueue(404, "{\"error\":\"not_found\"}");
    assertEquals(DbOverlayException.Kind.NOT_FOUND,
                 awaitError(mClient.departures(SIEGBURG, Instant.now(), 60).result()).getKind());

    mServer.enqueue(new MockResponse().setResponseCode(503).setHeader("Retry-After", "3600").setBody("{\"error\":\"upstream_unavailable\"}"));
    final DbOverlayException unavailable = awaitError(mClient.departures(SIEGBURG, Instant.now(), 60).result());
    assertEquals(DbOverlayException.Kind.UNAVAILABLE, unavailable.getKind());
    assertEquals(3600, unavailable.getRetryAfterSeconds());

    enqueue(401, "{\"error\":\"unauthorized\"}");
    assertEquals(DbOverlayException.Kind.UNAUTHORIZED,
                 awaitError(mClient.departures(SIEGBURG, Instant.now(), 60).result()).getKind());

    enqueue(200, "<html>proxy error</html>");
    assertEquals(DbOverlayException.Kind.FAILED,
                 awaitError(mClient.departures(SIEGBURG, Instant.now(), 60).result()).getKind());

    enqueue(200, "{\"trip\":{\"stops\":[{\"station\":{}}]}}");
    assertEquals(DbOverlayException.Kind.FAILED,
                 awaitError(mClient.trip("1", null, null, Instant.now(), SIEGBURG).result()).getKind());
  }

  @Test
  public void networkErrorIsFailed() throws Exception
  {
    final String url = mServer.url("/").toString();
    mServer.shutdown();
    final DbOverlayClient client = new DbOverlayClient(url, TOKEN, UA, DIRECT, new OkHttpClient.Builder());
    assertEquals(DbOverlayException.Kind.FAILED,
                 awaitError(client.departures(SIEGBURG, Instant.now(), 60).result()).getKind());
    mServer = new MockWebServer();
  }

  @Test
  public void cancelledCallNeverCompletes() throws Exception
  {
    mServer.enqueue(new MockResponse().setBodyDelay(2, TimeUnit.SECONDS).setHeader("Content-Type", "application/json").setBody(TRIP_523));
    final DbOverlayApi.Call<DbData.Trip> call = mClient.trip("523", null, null, Instant.now(), SIEGBURG);
    final CountDownLatch done = new CountDownLatch(1);
    call.result().onSuccess(v -> done.countDown());
    call.result().onFailure(e -> done.countDown());
    call.cancel();
    assertFalse(done.await(3, TimeUnit.SECONDS));
  }

  @Test
  public void rejectsInvalidUrl()
  {
    try
    {
      new DbOverlayClient("not a url", TOKEN, UA, DIRECT);
      fail();
    }
    catch (IllegalArgumentException expected)
    {
      // The message must not contain the token or the URL.
      assertFalse(String.valueOf(expected.getMessage()).contains(TOKEN));
    }
  }

  /** A server that never stops sending must not fill the memory. Chunked: the size is not announced. */
  @Test
  public void hugeResponseIsRejected() throws Exception
  {
    final byte[] blanks = new byte[1 << 20];
    java.util.Arrays.fill(blanks, (byte) ' ');
    final okio.Buffer body = new okio.Buffer().writeUtf8(DEPARTURES_SIEGBURG);
    for (int i = 0; i < 5; ++i)
      body.write(blanks);
    mServer.enqueue(new MockResponse().setHeader("Content-Type", "application/json").setChunkedBody(body, 1 << 16));
    assertEquals(DbOverlayException.Kind.FAILED,
                 awaitError(mClient.departures(SIEGBURG, Instant.now(), 60).result()).getKind());
  }
}
