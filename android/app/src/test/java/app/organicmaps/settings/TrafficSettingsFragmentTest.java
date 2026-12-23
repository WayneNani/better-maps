package app.organicmaps.settings;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class TrafficSettingsFragmentTest
{
  /** The settings crashed with an index of -1 after a selected TraFF app was uninstalled while another one was left. */
  @Test
  public void selectedAppThatIsNoLongerInstalled()
  {
    final CharSequence[] labels = {"Traffic app"};
    final CharSequence[] packages = {"org.example.traffic"};
    assertEquals("Traffic app", TrafficSettingsFragment.appLabel(labels, packages, "org.example.traffic").toString());
    assertEquals("org.example.gone", TrafficSettingsFragment.appLabel(labels, packages, "org.example.gone").toString());
  }
}
