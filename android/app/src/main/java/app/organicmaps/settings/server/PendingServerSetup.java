package app.organicmaps.settings.server;

import android.os.SystemClock;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

/**
 * A setup waiting for the user's decision. Held in memory only: intents, their extras and saved instance states end up
 * in the system (recent apps), where a token has no business.
 */
public final class PendingServerSetup
{
  /** A link that was opened but not shown for so long is forgotten, e.g. because the start of the app was aborted. */
  static final long MAX_AGE_MS = 10 * 60 * 1000;

  /** Either a setup or the reason why the link can't be used. */
  static final class Item
  {
    @Nullable
    final ServerSetup setup;
    @Nullable
    final ServerSetup.Problem problem;
    /** The link was pasted: the clipboard is emptied when the setup is taken over. */
    final boolean fromClipboard;

    Item(@Nullable ServerSetup setup, @Nullable ServerSetup.Problem problem, boolean fromClipboard)
    {
      this.setup = setup;
      this.problem = problem;
      this.fromClipboard = fromClipboard;
    }
  }

  @Nullable
  private static Item sItem;
  private static long sSetAtMs;

  private PendingServerSetup() {}

  /** Reads |link| and keeps the result until {@link #clear}. */
  static void setLink(@Nullable String link, boolean fromClipboard)
  {
    Item item;
    try
    {
      item = new Item(ServerSetup.parseLink(link), null, fromClipboard);
    }
    catch (ServerSetup.InvalidSetupException e)
    {
      item = new Item(null, e.problem, fromClipboard);
    }
    set(item, SystemClock.elapsedRealtime());
  }

  static void set(@NonNull ServerSetup setup)
  {
    set(new Item(setup, null, false), SystemClock.elapsedRealtime());
  }

  @VisibleForTesting
  static synchronized void set(@NonNull Item item, long nowMs)
  {
    sItem = item;
    sSetAtMs = nowMs;
  }

  public static boolean isPending()
  {
    return get() != null;
  }

  @Nullable
  static Item get()
  {
    return get(SystemClock.elapsedRealtime());
  }

  @VisibleForTesting
  @Nullable
  static synchronized Item get(long nowMs)
  {
    if (sItem != null && nowMs - sSetAtMs > MAX_AGE_MS)
      sItem = null;
    return sItem;
  }

  static synchronized void clear()
  {
    sItem = null;
  }

  /** Forgets |item|, but not another one that arrived meanwhile. */
  static synchronized void clear(@NonNull Item item)
  {
    if (sItem == item)
      sItem = null;
  }
}
