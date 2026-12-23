package app.organicmaps.sdk.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ServerUrlsTest
{
  @Test
  public void check()
  {
    for (String url :
         new String[] {"https://maps.example.org", " HTTPS://maps.example.org:8443/route/ ", "http://localhost:1",
                       "http://127.0.0.1", "http://10.0.2.2:65535", "http://192.168.178.20/x", "http://172.16.0.1",
                       "http://nas.local", "http://[::1]:80", "https://[2001:db8::1]/"})
      assertNull(url, ServerUrls.check(url));
    for (String url : new String[] {null, "", "  "})
      assertEquals(ServerUrls.Problem.EMPTY, ServerUrls.check(url));
    for (String url : new String[] {"http://maps.example.org", "http://8.8.8.8", "http://172.32.0.1", "http://nas",
                                    "http://10.0.0.1.example.org", "http://localhost.example.org"})
      assertEquals(url, ServerUrls.Problem.INSECURE, ServerUrls.check(url));
    for (String url :
         new String[] {"maps.example.org", "ftp://maps.example.org", "javascript:alert(1)", "https://", "https:///x",
                       "https://maps.example.org:99999", "https://maps.example.org:0", "https://maps.example.org:-1",
                       "https://user@maps.example.org", "https://maps.example.org@evil.example",
                       "https://maps.example.org\\@evil.example", "https://maps.example.org/?a=b",
                       "https://maps.example.org/#x", "https://maps example.org", "https://a..b", "https://[::1",
                       "https://maps.example.org/a b", "file:///etc/hosts", "content://x/y"})
      assertEquals(url, ServerUrls.Problem.INVALID, ServerUrls.check(url));
  }

  @Test
  public void origin()
  {
    assertEquals("https://maps.example.org:443", ServerUrls.origin(" HTTPS://Maps.Example.org/route/ "));
    assertEquals("https://maps.example.org:8443", ServerUrls.origin("https://maps.example.org:8443"));
    assertEquals("http://10.0.2.2:80", ServerUrls.origin("http://10.0.2.2"));
    assertEquals("http://[::1]:18100", ServerUrls.origin("http://[::1]:18100"));
    assertNull(ServerUrls.origin("http://maps.example.org"));
    assertNull(ServerUrls.origin(null));
  }

  @Test
  public void displayHost()
  {
    assertEquals("maps.example.org", ServerUrls.displayHost("https://maps.example.org:443/route"));
    assertEquals("maps.example.org:8443", ServerUrls.displayHost("https://maps.example.org:8443/route"));
    assertEquals("10.0.2.2:18100", ServerUrls.displayHost("http://10.0.2.2:18100"));
    // Look-alike letters are shown in the form that differs from the original.
    assertNull(ServerUrls.displayHost("https://m\u0430ps.example.org"));
    assertTrue(ServerUrls.displayHost("https://xn--mps-7cd.example.org").startsWith("xn--"));
  }

  @Test
  public void migrateStored()
  {
    assertEquals("https://a.example/x", ServerUrls.migrateStored(" https://a.example/x "));
    assertEquals("http://10.0.2.2:80", ServerUrls.migrateStored("http://10.0.2.2:80"));
    assertEquals("https://a.example/x/", ServerUrls.migrateStored("HTTP://a.example/x/"));
    assertEquals("https://a.example", ServerUrls.migrateStored("http://a.example:80"));
    assertEquals("https://a.example:8080/y", ServerUrls.migrateStored("http://a.example:8080/y"));
    assertNull(ServerUrls.migrateStored("https://a.example:99999"));
    assertNull(ServerUrls.migrateStored(""));
    assertNull(ServerUrls.migrateStored(null));
  }
}
