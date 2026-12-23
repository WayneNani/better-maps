package app.organicmaps.maplayer;

import android.content.Context;
import android.content.Intent;
import androidx.annotation.NonNull;
import androidx.fragment.app.Fragment;
import app.organicmaps.R;
import app.organicmaps.base.BaseToolbarActivity;
import app.organicmaps.settings.TrafficSettingsFragment;

/** Opens the traffic settings directly from the map layers menu (better-maps). */
public class TrafficLayerSettingsActivity extends BaseToolbarActivity
{
  public static void start(@NonNull Context context)
  {
    context.startActivity(new Intent(context, TrafficLayerSettingsActivity.class));
  }

  @Override
  protected int getToolbarTitle()
  {
    return R.string.prefs_group_traffic;
  }

  @Override
  protected Class<? extends Fragment> getFragmentClass()
  {
    return TrafficSettingsFragment.class;
  }
}
