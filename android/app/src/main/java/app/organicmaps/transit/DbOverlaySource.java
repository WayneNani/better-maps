package app.organicmaps.transit;

import androidx.annotation.Nullable;
import app.organicmaps.sdk.transit.db.DbOverlayService;

/** The DB overlay if the user switched it on and configured a server, else null (asked before each use). */
public interface DbOverlaySource
{
  DbOverlaySource NONE = () -> null;

  @Nullable
  DbOverlayService get();
}
