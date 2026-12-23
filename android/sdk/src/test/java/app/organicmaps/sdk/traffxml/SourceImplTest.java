package app.organicmaps.sdk.traffxml;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Build;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.shadows.ShadowApplication;

@RunWith(RobolectricTestRunner.class)
public final class SourceImplTest
{
  private static final String FEED = "<feed/>";

  private final Application mApp = RuntimeEnvironment.getApplication();
  private final List<String> mFeeds = new ArrayList<>();

  private final class Source07 extends SourceImplV0_7
  {
    Source07(Context context)
    {
      super(context, 0);
    }

    @Override
    protected void onFeedReceived(String feed)
    {
      mFeeds.add(feed);
    }
  }

  private final class Source08 extends SourceImplV0_8
  {
    Source08(Context context)
    {
      super(context, 0, "org.example.source");
    }

    @Override
    protected void onFeedReceived(String feed)
    {
      mFeeds.add(feed);
    }
  }

  private List<SourceImpl> sources(Context context)
  {
    return List.of(new Source07(context), new Source08(context));
  }

  private List<ShadowApplication.Wrapper> registrations(BroadcastReceiver receiver)
  {
    final List<ShadowApplication.Wrapper> result = new ArrayList<>();
    for (ShadowApplication.Wrapper wrapper : Shadows.shadowOf(mApp).getRegisteredReceivers())
      if (wrapper.getBroadcastReceiver() == receiver)
        result.add(wrapper);
    return result;
  }

  private static Intent feed07()
  {
    return new Intent(AndroidTransport.ACTION_TRAFF_PUSH).putExtra(AndroidTransport.EXTRA_FEED, FEED);
  }

  /** Feeds come from other apps. Without a flag, Android 14+ throws a SecurityException. */
  @Test
  public void receiverIsRegisteredOnceAndExported()
  {
    for (SourceImpl source : sources(mApp))
    {
      // The core subscribes again whenever the active maps change.
      source.subscribe("<filter_list/>");
      source.subscribe("<filter_list/>");
      final List<ShadowApplication.Wrapper> registrations = registrations(source);
      assertEquals(source.getClass().getName(), 1, registrations.size());
      // The flags do not exist on older versions, where ContextCompat drops them.
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
        assertEquals(source.getClass().getName(), Context.RECEIVER_EXPORTED,
                     registrations.get(0).flags & (Context.RECEIVER_EXPORTED | Context.RECEIVER_NOT_EXPORTED));

      source.unsubscribe();
      assertTrue(source.getClass().getName(), registrations(source).isEmpty());
    }
  }

  @Test
  public void unsubscribeWithoutSubscriptionIsHarmless()
  {
    for (SourceImpl source : sources(mApp))
    {
      source.unsubscribe();
      source.subscribe("<filter_list/>");
      source.unsubscribe();
      source.unsubscribe();
    }
  }

  /** The setting is saved before it is applied: an exception here would come back with every start of the app. */
  @Test
  public void failingRegistrationDoesNotThrow()
  {
    final Context failing = new ContextWrapper(mApp) {
      @Override
      public Intent registerReceiver(BroadcastReceiver receiver, IntentFilter filter)
      {
        throw new SecurityException("test");
      }

      @Override
      public Intent registerReceiver(BroadcastReceiver receiver, IntentFilter filter, int flags)
      {
        throw new SecurityException("test");
      }

      @Override
      public Intent registerReceiver(BroadcastReceiver receiver, IntentFilter filter, String permission,
                                     android.os.Handler handler, int flags)
      {
        throw new SecurityException("test");
      }
    };
    for (SourceImpl source : sources(failing))
    {
      source.subscribe("<filter_list/>");
      source.unsubscribe();
    }
  }

  @Test
  public void feedsAreOnlyAcceptedWhileSubscribed()
  {
    final Source07 source = new Source07(mApp);
    source.onReceive(mApp, feed07());
    assertTrue(mFeeds.isEmpty());

    source.subscribe(null);
    source.onReceive(mApp, feed07());
    assertEquals(List.of(FEED), mFeeds);

    // E.g. a broadcast which was already on its way when the user turned the setting off.
    source.unsubscribe();
    source.onReceive(mApp, feed07());
    assertEquals(1, mFeeds.size());
  }

  /** The receivers are exported, any app can send anything. */
  @Test
  public void malformedIntentsAreIgnored()
  {
    for (SourceImpl source : sources(mApp))
    {
      source.subscribe("<filter_list/>");
      source.onReceive(mApp, null);
      source.onReceive(mApp, new Intent());
      for (String action :
           new String[] {AndroidTransport.ACTION_TRAFF_PUSH, AndroidTransport.ACTION_TRAFF_SUBSCRIBE,
                         AndroidTransport.ACTION_TRAFF_SUBSCRIPTION_CHANGE, AndroidTransport.ACTION_TRAFF_UNSUBSCRIBE,
                         AndroidTransport.ACTION_TRAFF_HEARTBEAT})
      {
        source.onReceive(mApp, new Intent(action));
        source.onReceive(mApp, new Intent(action).setData(Uri.parse("content://org.example.evil/feed")));
        source.onReceive(mApp, new Intent(action)
                                   .setData(Uri.parse("content://org.example.evil/feed"))
                                   .putExtra(AndroidTransport.EXTRA_SUBSCRIPTION_ID, "guessed"));
      }
      source.unsubscribe();
    }
    assertFalse(mFeeds.contains("guessed"));
    assertTrue(mFeeds.isEmpty());
  }
}
