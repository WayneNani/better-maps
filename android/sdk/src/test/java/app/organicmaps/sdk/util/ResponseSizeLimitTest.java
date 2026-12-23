package app.organicmaps.sdk.util;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okio.Buffer;
import okio.GzipSink;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class ResponseSizeLimitTest
{
  private static final int LIMIT = 100_000;

  private MockWebServer mServer;
  private final OkHttpClient mClient = new OkHttpClient.Builder().addInterceptor(new ResponseSizeLimit(LIMIT)).build();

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

  private byte[] get() throws IOException
  {
    try (Response response = mClient.newCall(new Request.Builder().url(mServer.url("/")).build()).execute())
    {
      return response.body().bytes();
    }
  }

  private void assertTooLarge()
  {
    try
    {
      get();
      fail("Not limited");
    }
    catch (IOException e)
    {
      assertTrue(e.toString(), ResponseSizeLimit.isTooLarge(e));
    }
  }

  @Test
  public void upToTheLimit() throws IOException
  {
    mServer.enqueue(new MockResponse().setBody(new Buffer().write(new byte[LIMIT])));
    assertEquals(LIMIT, get().length);
    mServer.enqueue(new MockResponse().setChunkedBody(new Buffer().write(new byte[LIMIT]), 1000));
    assertEquals(LIMIT, get().length);
    mServer.enqueue(new MockResponse());
    assertEquals(0, get().length);
  }

  @Test
  public void aboveTheLimit() throws IOException
  {
    mServer.enqueue(new MockResponse().setBody(new Buffer().write(new byte[LIMIT + 1])));
    assertTooLarge();
    mServer.enqueue(new MockResponse().setChunkedBody(new Buffer().write(new byte[LIMIT + 1]), 1000));
    assertTooLarge();
    // A small compressed body with a large content.
    final Buffer zipped = new Buffer();
    try (GzipSink sink = new GzipSink(zipped))
    {
      sink.write(new Buffer().write(new byte[LIMIT + 1]), LIMIT + 1);
    }
    assertTrue(zipped.size() < 1000);
    mServer.enqueue(new MockResponse().setHeader("Content-Encoding", "gzip").setBody(zipped));
    assertTooLarge();
  }

  /** Used by HttpClient for the responses of the C++ core. */
  @Test
  public void copy() throws IOException
  {
    final byte[] data = new byte[1000];
    data[999] = 7;
    final ByteArrayOutputStream out = new ByteArrayOutputStream();
    ResponseSizeLimit.copy(new ByteArrayInputStream(data), out, new byte[64], 1000);
    assertArrayEquals(data, out.toByteArray());
    try
    {
      ResponseSizeLimit.copy(new ByteArrayInputStream(data), new ByteArrayOutputStream(), new byte[64], 999);
      fail("Not limited");
    }
    catch (IOException e)
    {
      assertTrue(ResponseSizeLimit.isTooLarge(e));
      assertFalse(ResponseSizeLimit.isTooLarge(new IOException("x")));
    }
  }
}
