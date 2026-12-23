package app.organicmaps.sdk.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import androidx.annotation.NonNull;
import app.organicmaps.sdk.util.ServerProbe.Result;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class ServerProbeTest
{
  private MockWebServer mServer;
  private final ServerProbe mProbe = new ServerProbe("Test/1");

  @Before
  public void setUp() throws IOException
  {
    mServer = new MockWebServer();
    mServer.start();
  }

  @After
  public void tearDown() throws IOException
  {
    mServer.shutdown();
  }

  @NonNull
  private String url(@NonNull String path)
  {
    return "http://localhost:" + mServer.getPort() + path;
  }

  @NonNull
  private Result get(int code)
  {
    mServer.enqueue(new MockResponse().setResponseCode(code));
    return mProbe.probe(url("/db"), "/v1/status", null, "T0");
  }

  @Test
  public void sendsTheToken() throws Exception
  {
    assertEquals(Result.OK, get(200));
    final RecordedRequest request = mServer.takeRequest();
    assertEquals("GET", request.getMethod());
    assertEquals("/db/v1/status", request.getPath());
    assertEquals("Bearer T0", request.getHeader("Authorization"));
    assertEquals("Test/1", request.getHeader("User-Agent"));
  }

  @Test
  public void queryAndTrailingSlash() throws Exception
  {
    mServer.enqueue(new MockResponse().setResponseCode(400));
    assertEquals(Result.OK, mProbe.probe(url("/indoor/"), "/v1/venues?bbox=0,0,0.01,0.01", null, "T0"));
    assertEquals("/indoor/v1/venues?bbox=0,0,0.01,0.01", mServer.takeRequest().getPath());
  }

  @Test
  public void postsJson() throws Exception
  {
    mServer.enqueue(new MockResponse().setResponseCode(400));
    assertEquals(Result.OK, mProbe.probe(url("/route"), "/v1/route", "{\"points\":[]}", "T0"));
    final RecordedRequest request = mServer.takeRequest();
    assertEquals("POST", request.getMethod());
    // The path is not doubled, but "/route" alone is not the endpoint.
    assertEquals("/route/v1/route", request.getPath());
    assertEquals("{\"points\":[]}", request.getBody().readUtf8());
  }

  @Test
  public void withoutToken() throws Exception
  {
    mServer.enqueue(new MockResponse().setResponseCode(405));
    assertEquals(Result.OK, mProbe.probe(url("/traffic/"), "", null, ""));
    final RecordedRequest request = mServer.takeRequest();
    assertEquals("/traffic/", request.getPath());
    assertNull(request.getHeader("Authorization"));
  }

  @Test
  public void codes()
  {
    assertEquals(Result.TOKEN_REJECTED, get(401));
    assertEquals(Result.TOKEN_REJECTED, get(403));
    assertEquals(Result.NOT_FOUND, get(404));
    assertEquals(Result.NOT_FOUND, get(405));
    assertEquals(Result.OK, get(429));
    assertEquals(Result.SERVER_ERROR, get(502));
  }

  /** The token must not follow a redirect to another server. */
  @Test
  public void redirectsAreNotFollowed()
  {
    mServer.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", url("/other")));
    mServer.enqueue(new MockResponse());
    assertEquals(Result.NOT_FOUND, mProbe.probe(url("/db"), "/v1/status", null, "T0"));
    assertEquals(1, mServer.getRequestCount());
  }

  @Test
  public void unusable() throws IOException
  {
    assertEquals(Result.UNREACHABLE, mProbe.probe("https://host:99999", "/v1/status", null, "T0"));
    assertEquals(Result.UNREACHABLE, mProbe.probe("http://public.example", "/v1/status", null, "T0"));
    assertEquals(Result.TOKEN_REJECTED, mProbe.probe(url("/db"), "/v1/status", null, "a\nb"));
    assertEquals(0, mServer.getRequestCount());
    final String gone = url("/db");
    mServer.shutdown();
    assertEquals(Result.UNREACHABLE, mProbe.probe(gone, "/v1/status", null, "T0"));
  }

  /** Something that doesn't speak TLS. */
  @Test
  public void noSecureConnection() throws Exception
  {
    try (ServerSocket socket = new ServerSocket(0))
    {
      final Thread server = new Thread(() -> {
        try (Socket client = socket.accept())
        {
          client.getOutputStream().write("HTTP/1.1 400 Bad Request\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
          client.getOutputStream().flush();
          client.shutdownOutput();
          while (client.getInputStream().read() != -1)
          {
            // Until the client gives up.
          }
        }
        catch (IOException ignored)
        {
          // The client closed the connection.
        }
      });
      server.start();
      assertEquals(Result.CERTIFICATE,
                   mProbe.probe("https://127.0.0.1:" + socket.getLocalPort(), "/v1/status", null, "T0"));
      server.join(5000);
    }
  }
}
