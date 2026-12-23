package app.organicmaps.settings.server;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import androidx.annotation.Nullable;

/**
 * Receives setup links ({@link ServerSetup}), e.g. from the camera app. Without a screen: it reads the link into
 * memory, drops it from the intent and opens {@link OwnServerActivity}, which asks the user. Nothing is stored here and
 * the link is never logged.
 */
public class ServerSetupLinkActivity extends Activity
{
  @Override
  protected void onCreate(@Nullable Bundle savedInstanceState)
  {
    super.onCreate(savedInstanceState);
    final Intent intent = getIntent();
    if (intent != null && intent.getData() != null)
    {
      PendingServerSetup.setLink(intent.getDataString(), false);
      setIntent(new Intent());
      OwnServerActivity.startForSetup(this);
    }
    finishAndRemoveTask();
  }
}
