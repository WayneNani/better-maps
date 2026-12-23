package app.organicmaps.settings.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.util.Base64;
import androidx.annotation.NonNull;
import androidx.annotation.StringRes;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import app.organicmaps.R;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;

/** The confirmation text of a setup link, and which activities can be reached from outside. Changes no settings. */
@RunWith(AndroidJUnit4.class)
public class ServerSetupDialogTest
{
  private final Context mContext = InstrumentationRegistry.getInstrumentation().getTargetContext();

  @NonNull
  private static ServerSetup parse(@NonNull String json) throws Exception
  {
    return ServerSetup.parseLink("bettermaps://server-setup/1#"
                                 + Base64.encodeToString(json.getBytes(StandardCharsets.UTF_8),
                                                         Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP));
  }

  @NonNull
  private String message(@NonNull ServerSetup setup, @NonNull OwnServerSettings.Change... changes)
  {
    return ServerSetupDialogFragment.message(mContext, setup, Arrays.asList(changes)).toString();
  }

  @NonNull
  private String text(@StringRes int id, @NonNull Object... args)
  {
    return mContext.getString(id, args);
  }

  @Test
  public void anotherServerIsNamedWithAWarning() throws Exception
  {
    final ServerSetup setup = parse("{\"name\":\"Zuhause\",\"url\":\"https://new.example\",\"token\":\"secret-token\","
                                    + "\"services\":{\"route\":{},\"db\":{\"url\":\"https://db.example\"}}}");
    final String text =
        message(setup,
                new OwnServerSettings.Change(OwnServerService.ROUTE, "https://new.example/route", "secret-token",
                                             "https://old.example/route", false, true, true),
                new OwnServerSettings.Change(OwnServerService.DB, "https://db.example", "", "", false, false, false));
    assertTrue(text, text.contains(text(R.string.own_server_dialog_warning)));
    assertTrue(text, text.contains(text(R.string.own_server_dialog_host, "new.example")));
    assertTrue(text, text.contains(text(R.string.own_server_dialog_host, "db.example")));
    assertTrue(text, text.contains(text(R.string.own_server_dialog_replaces, "old.example")));
    assertTrue(text, text.contains(text(R.string.own_server_dialog_token_replaced)));
    assertTrue(text, text.contains(text(R.string.own_server_dialog_token_missing)));
    assertTrue(text, text.contains(text(R.string.own_server_dialog_enabled)));
    assertTrue(text, text.contains(text(R.string.own_server_route_sends)));
    assertTrue(text, text.contains(text(R.string.own_server_dialog_name, "Zuhause")));
    assertFalse("Token shown", text.contains("secret-token"));
  }

  /** The first setup replaces the preset third-party traffic service: named, but no alarm. */
  @Test
  public void replacingThePresetIsNoWarning() throws Exception
  {
    final String text = message(parse("{\"services\":{\"traffic\":{\"url\":\"https://new.example/traffic/\"}}}"),
                                new OwnServerSettings.Change(OwnServerService.TRAFFIC, "https://new.example/traffic/",
                                                             "", "https://public.example/", true, false, false));
    assertTrue(text, text.contains(text(R.string.own_server_dialog_replaces, "public.example")));
    assertTrue(text, text.contains(text(R.string.own_server_dialog_trust)));
    assertFalse(text, text.contains(text(R.string.own_server_dialog_warning)));
  }

  @Test
  public void oneServerIsNamedOnce() throws Exception
  {
    final ServerSetup setup = parse("{\"url\":\"http://192.168.1.5:8080\",\"services\":{\"route\":{},\"indoor\":{}}}");
    final String text = message(setup,
                                new OwnServerSettings.Change(OwnServerService.ROUTE, "http://192.168.1.5:8080/route",
                                                             "", "http://192.168.1.5:8080/route", false, true, false),
                                new OwnServerSettings.Change(OwnServerService.INDOOR, "http://192.168.1.5:8080/indoor",
                                                             "", "", false, false, false));
    final String host = text(R.string.own_server_dialog_host_plain, "192.168.1.5:8080");
    assertTrue(text, text.startsWith(host));
    assertEquals(text, text.indexOf(host), text.lastIndexOf(host));
    assertFalse(text, text.contains(text(R.string.own_server_dialog_warning)));
    assertTrue(text, text.contains(text(R.string.own_server_dialog_token_kept)));
  }

  @Test
  public void onlyTheLinkActivityIsReachable() throws Exception
  {
    final PackageManager packages = mContext.getPackageManager();
    final Intent link = new Intent(Intent.ACTION_VIEW, Uri.parse("bettermaps://server-setup/1#e30"))
                            .addCategory(Intent.CATEGORY_BROWSABLE)
                            .setPackage(mContext.getPackageName());
    final List<ResolveInfo> targets = packages.queryIntentActivities(link, PackageManager.MATCH_DEFAULT_ONLY);
    assertEquals(1, targets.size());
    final ActivityInfo activity = targets.get(0).activityInfo;
    assertEquals(ServerSetupLinkActivity.class.getName(), activity.name);
    // The link has tokens: it must not stay in the recent apps.
    assertTrue((activity.flags & ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS) != 0);
    assertTrue((activity.flags & ActivityInfo.FLAG_NO_HISTORY) != 0);

    final Intent other =
        new Intent(Intent.ACTION_VIEW, Uri.parse("bettermaps://something-else")).setPackage(mContext.getPackageName());
    assertEquals(Collections.emptyList(), packages.queryIntentActivities(other, PackageManager.MATCH_DEFAULT_ONLY));

    for (ActivityInfo info :
         packages.getPackageInfo(mContext.getPackageName(), PackageManager.GET_ACTIVITIES).activities)
      if (info.name.equals(OwnServerActivity.class.getName()))
        assertFalse(info.exported);
  }
}
