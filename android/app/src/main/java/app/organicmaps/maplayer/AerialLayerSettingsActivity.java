package app.organicmaps.maplayer;

import android.content.Context;
import android.content.Intent;
import androidx.annotation.NonNull;
import androidx.fragment.app.Fragment;
import app.organicmaps.R;
import app.organicmaps.base.BaseToolbarActivity;
import app.organicmaps.settings.AerialImagerySettingsFragment;

/** Opens the aerial imagery server settings directly from the map layers menu (better-maps). */
public class AerialLayerSettingsActivity extends BaseToolbarActivity
{
  public static void start(@NonNull Context context)
  {
    context.startActivity(new Intent(context, AerialLayerSettingsActivity.class));
  }

  @Override
  protected int getToolbarTitle()
  {
    return R.string.aerial_imagery_server_title;
  }

  @Override
  protected Class<? extends Fragment> getFragmentClass()
  {
    return AerialImagerySettingsFragment.class;
  }
}
