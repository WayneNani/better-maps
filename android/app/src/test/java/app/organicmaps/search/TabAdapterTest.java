package app.organicmaps.search;

import static org.junit.Assert.assertEquals;

import java.util.List;
import org.junit.Test;

public class TabAdapterTest
{
  private static final List<TabAdapter.Tab> TABS = List.of(TabAdapter.Tab.HISTORY, TabAdapter.Tab.CATEGORIES);

  @Test
  public void categoriesInsteadOfAnEmptyHistory()
  {
    assertEquals(1, TabAdapter.initialPosition(TABS, 0, true));
    assertEquals(0, TabAdapter.initialPosition(TABS, 0, false));
    assertEquals(1, TabAdapter.initialPosition(TABS, 1, true));
    assertEquals(1, TabAdapter.initialPosition(TABS, 1, false));
  }

  @Test
  public void historySwitchedOff()
  {
    assertEquals(0, TabAdapter.initialPosition(List.of(TabAdapter.Tab.CATEGORIES), 0, true));
    // The last tab was the second one before the history was switched off.
    assertEquals(0, TabAdapter.initialPosition(List.of(TabAdapter.Tab.CATEGORIES), 1, false));
  }
}
