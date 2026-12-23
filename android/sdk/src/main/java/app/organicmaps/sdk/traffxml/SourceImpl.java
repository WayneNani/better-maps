package app.organicmaps.sdk.traffxml;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.IntentFilter;
import androidx.core.content.ContextCompat;
import app.organicmaps.sdk.util.log.Logger;

/**
 * Abstract superclass for TraFF source implementations.
 *
 * TraFF sources are other apps, i.e. the receiver has to be exported, and any app on the device can send it an intent.
 * Therefore, it is only registered while the core is subscribed (the user enabled the source, and traffic is on), and
 * intents which arrive at any other time are ignored. Whatever is received must be treated as untrusted input. All a
 * malicious app can achieve is showing wrong traffic messages: for TraFF 0.7 there is no way to tell who sent a feed
 * (see {@link SourceImplV0_7}); for TraFF 0.8 the subscription ID and the content provider have to match.
 *
 * Methods which are called by the core must not throw: the core cannot do anything about it, and as the setting is
 * stored, the app would crash again at every start.
 */
public abstract class SourceImpl extends BroadcastReceiver
{
  /**
   * Creates a new instance.
   * 
   * @param context The application context
   */
  public SourceImpl(Context context, long nativeManager)
  {
    super();
    this.context = context;
    this.nativeManager = nativeManager;
  }
  
  protected Context context;

  /** Whether the receiver is registered. Used by the core's threads and the main thread. */
  private boolean mIsRegistered = false;

  /**
   * Registers this receiver, unless it is registered already.
   *
   * @return whether the receiver is registered now
   */
  protected synchronized boolean register(IntentFilter filter)
  {
    if (mIsRegistered)
      return true;
    try
    {
      ContextCompat.registerReceiver(context, this, filter, ContextCompat.RECEIVER_EXPORTED);
      mIsRegistered = true;
    }
    catch (RuntimeException e)
    {
      Logger.w(getClass().getSimpleName(), "Cannot register receiver", e);
    }
    return mIsRegistered;
  }

  /**
   * Unregisters this receiver if it is registered.
   *
   * @return whether the receiver was registered
   */
  protected synchronized boolean unregister()
  {
    if (!mIsRegistered)
      return false;
    mIsRegistered = false;
    try
    {
      context.unregisterReceiver(this);
    }
    catch (RuntimeException e)
    {
      Logger.w(getClass().getSimpleName(), "Cannot unregister receiver", e);
    }
    return true;
  }

  protected synchronized boolean isRegistered()
  {
    return mIsRegistered;
  }
  
  /**
   * The native `TraffSourceManager` instance.
   */
  protected long nativeManager;
  
  /**
   * Subscribes to a traffic source.
   * 
   * @param filterList The filter list in XML format
   */
  public abstract void subscribe(String filterList);
  
  /**
   * Changes an existing traffic subscription.
   * 
   * @param filterList The filter list in XML format
   */
  public abstract void changeSubscription(String filterList);
  
  /**
   * Unsubscribes from a traffic source we are subscribed to.
   */
  public abstract void unsubscribe();
  
  /**
   * Forwards a newly received TraFF feed to the traffic module for processing.
   *
   * Called when a TraFF feed is received. This is a wrapper around {@link #onFeedReceivedImpl(long, String)}.
   *
   * @param feed The TraFF feed
   */
  protected void onFeedReceived(String feed)
  {
    onFeedReceivedImpl(nativeManager, feed);
  }
  
  /**
   * Forwards a newly received TraFF feed to the traffic module for processing.
   *
   * Called when a TraFF feed is received.
   *
   * @param nativeManager The native `TraffSourceManager` instance
   * @param feed The TraFF feed
   */
  protected static native void onFeedReceivedImpl(long nativeManager, String feed);
}
