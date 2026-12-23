package app.organicmaps.settings.server;

import android.content.Context;
import android.content.Intent;
import androidx.annotation.NonNull;
import androidx.fragment.app.Fragment;
import app.organicmaps.R;
import app.organicmaps.settings.SettingsActivity;

/** Opens "Own server" directly, e.g. for a setup link. The setup itself is in {@link PendingServerSetup}. */
public class OwnServerActivity extends SettingsActivity
{
  /** Survives the detour over the splash screen when the app was not running. Contains nothing of the link. */
  private static final String EXTRA_SETUP = "own_server_setup";

  public static void start(@NonNull Context context)
  {
    context.startActivity(new Intent(context, OwnServerActivity.class));
  }

  static void startForSetup(@NonNull Context context)
  {
    // CLEAR_TOP: an open instance starts afresh and shows the new setup, not an older one.
    context.startActivity(new Intent(context, OwnServerActivity.class)
                              .putExtra(EXTRA_SETUP, true)
                              .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
  }

  /** @return whether the start of the app was caused by a setup link that still waits for a decision. */
  public static boolean isSetupRequest(@NonNull Intent intent)
  {
    return intent.getBooleanExtra(EXTRA_SETUP, false) && PendingServerSetup.isPending();
  }

  @Override
  protected int getToolbarTitle()
  {
    return R.string.own_server_title;
  }

  @Override
  protected Class<? extends Fragment> getFragmentClass()
  {
    return OwnServerSettingsFragment.class;
  }
}
