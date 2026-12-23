package app.organicmaps.sdk.transit;

import static org.junit.Assert.assertEquals;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public class LazyTransitServiceTest
{
  @Test
  public void createsTheServiceOnceWithTheFirstRequest()
  {
    final AtomicInteger created = new AtomicInteger();
    final TransitServiceConfig config = TransitServiceConfig.builder("test").setBaseUrl("http://127.0.0.1:1/").build();
    final LazyTransitService lazy = new LazyTransitService(() -> {
      created.incrementAndGet();
      return new OnlineTransitService(config, Runnable::run);
    });
    assertEquals(0, created.get());
    lazy.closestStopWithTimes(1, 2, 3);
    lazy.closestStopWithTimes(1, 2, 3);
    assertEquals(1, created.get());
  }
}
