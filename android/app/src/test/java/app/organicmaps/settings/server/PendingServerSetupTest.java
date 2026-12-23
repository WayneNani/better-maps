package app.organicmaps.settings.server;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import org.junit.After;
import org.junit.Test;

public class PendingServerSetupTest
{
  private final PendingServerSetup.Item mFirst = new PendingServerSetup.Item(null, ServerSetup.Problem.DAMAGED, false);
  private final PendingServerSetup.Item mSecond = new PendingServerSetup.Item(null, ServerSetup.Problem.EMPTY, true);

  @After
  public void tearDown()
  {
    PendingServerSetup.clear();
  }

  @Test
  public void isForgottenAfterAWhile()
  {
    PendingServerSetup.set(mFirst, 1000);
    assertSame(mFirst, PendingServerSetup.get(1000 + PendingServerSetup.MAX_AGE_MS));
    assertNull(PendingServerSetup.get(1001 + PendingServerSetup.MAX_AGE_MS));
    // For good.
    assertNull(PendingServerSetup.get(1000));
  }

  @Test
  public void decisionOnlyClearsWhatWasShown()
  {
    PendingServerSetup.set(mFirst, 0);
    PendingServerSetup.set(mSecond, 0);
    PendingServerSetup.clear(mFirst);
    assertSame(mSecond, PendingServerSetup.get(0));
    PendingServerSetup.clear(mSecond);
    assertNull(PendingServerSetup.get(0));
  }
}
