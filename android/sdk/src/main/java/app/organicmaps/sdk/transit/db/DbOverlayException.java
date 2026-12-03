package app.organicmaps.sdk.transit.db;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/** A failed request to the DB overlay server. The app falls back to the feed's data silently in every case. */
public final class DbOverlayException extends Exception
{
  public enum Kind
  {
    /** Station or train unknown to DB (404). */
    NOT_FOUND,
    /** DB blocks or the server pauses its requests (503), see {@link #getRetryAfterSeconds()}. */
    UNAVAILABLE,
    /** Wrong or missing token (401/403). */
    UNAUTHORIZED,
    /** Too many requests of this device (429). */
    RATE_LIMITED,
    /** Network, timeout, unexpected answer, other HTTP errors. */
    FAILED
  }

  @NonNull
  private final Kind mKind;
  private final int mStatus;
  private final long mRetryAfterSeconds;

  public DbOverlayException(@NonNull Kind kind, int status, long retryAfterSeconds, @NonNull String message,
                            @Nullable Throwable cause)
  {
    super(message, cause);
    mKind = kind;
    mStatus = status;
    mRetryAfterSeconds = retryAfterSeconds;
  }

  @NonNull
  public Kind getKind()
  {
    return mKind;
  }

  /** HTTP status, 0 without an answer. */
  public int getStatus()
  {
    return mStatus;
  }

  /** Seconds to wait before the next request (Retry-After), 0 if not given. */
  public long getRetryAfterSeconds()
  {
    return mRetryAfterSeconds;
  }

  @NonNull
  static Kind kindOf(int status)
  {
    switch (status)
    {
    case 404: return Kind.NOT_FOUND;
    case 503: return Kind.UNAVAILABLE;
    case 401:
    case 403: return Kind.UNAUTHORIZED;
    case 429: return Kind.RATE_LIMITED;
    default: return Kind.FAILED;
    }
  }
}
