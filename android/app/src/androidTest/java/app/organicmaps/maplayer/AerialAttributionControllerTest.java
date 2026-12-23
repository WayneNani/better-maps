package app.organicmaps.maplayer;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import app.organicmaps.settings.AerialImagerySettings;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** The view of the map is watched only while the aerial imagery layer is on and the map is visible. */
@RunWith(AndroidJUnit4.class)
public class AerialAttributionControllerTest
{
  /** Own preferences: the settings of the app stay as they are. */
  private static final class TestContext extends ContextWrapper
  {
    TestContext(@NonNull Context base)
    {
      super(base);
    }

    @Override
    public Context getApplicationContext()
    {
      return this;
    }

    @Override
    public SharedPreferences getSharedPreferences(String name, int mode)
    {
      return super.getSharedPreferences(name + "_attribution_test", mode);
    }
  }

  private Context mContext;
  private AerialImagerySettings mSettings;

  @Before
  public void setUp()
  {
    mContext = new TestContext(InstrumentationRegistry.getInstrumentation().getTargetContext());
    mSettings = AerialImagerySettings.get(mContext);
    mSettings.setUrl("https://127.0.0.1:9");
    mSettings.setToken("test");
    mSettings.setEnabled(false);
  }

  @After
  public void tearDown()
  {
    mContext.deleteSharedPreferences(AerialImagerySettings.PREFS_NAME + "_attribution_test");
  }

  @Test
  public void watchesTheMapOnlyWhileTheLayerIsOn()
  {
    InstrumentationRegistry.getInstrumentation().runOnMainSync(this::switchLayer);
  }

  private void switchLayer()
  {
    final AerialAttributionController controller = new AerialAttributionController(new TextView(mContext), () -> false);
    controller.onResume();
    assertFalse(controller.isPolling());
    mSettings.setEnabled(true);
    assertTrue(controller.isPolling());
    mSettings.setEnabled(false);
    assertFalse(controller.isPolling());

    mSettings.setEnabled(true);
    controller.onPause();
    assertFalse(controller.isPolling());
    controller.onResume();
    assertTrue(controller.isPolling());
    controller.onDestroy();
    assertFalse(controller.isPolling());
  }
}
