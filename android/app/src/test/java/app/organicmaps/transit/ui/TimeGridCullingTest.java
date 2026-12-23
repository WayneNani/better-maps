package app.organicmaps.transit.ui;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class TimeGridCullingTest
{
  private static boolean visible(float left, float right)
  {
    // The axis ends at 100, the view port at 500; time labels stand out 20 on both sides.
    return TimeGridView.isColumnVisible(left, right, 100, 500, 20);
  }

  @Test
  public void onlyColumnsInViewAreDrawn()
  {
    assertTrue(visible(200, 256));
    assertFalse(visible(20, 76));
    assertFalse(visible(524, 580));
  }

  @Test
  public void timeLabelsAtTheEdgesStayVisible()
  {
    assertTrue(visible(30, 86));
    assertTrue(visible(515, 571));
  }
}
