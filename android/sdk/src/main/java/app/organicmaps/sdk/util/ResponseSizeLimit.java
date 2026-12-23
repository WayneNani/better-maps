package app.organicmaps.sdk.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;
import okio.ForwardingSource;
import okio.Okio;

/**
 * Limits the size of response bodies that are read into memory (better-maps), counted after decompression. Without it
 * a broken or hostile server could fill the memory; Content-Length alone doesn't help, chunked and compressed
 * responses don't have one.
 */
public final class ResponseSizeLimit implements Interceptor
{
  /** The body is larger than allowed. Repeating the request won't help. */
  public static final class TooLargeException extends IOException
  {
    TooLargeException(long limit)
    {
      super("Response larger than " + limit + " bytes");
    }
  }

  private final long mLimit;

  /** @param limit largest body in bytes. Add with {@code OkHttpClient.Builder.addInterceptor}. */
  public ResponseSizeLimit(long limit)
  {
    mLimit = limit;
  }

  /** @return whether a {@link TooLargeException} is in the cause chain of |error|. */
  public static boolean isTooLarge(@Nullable Throwable error)
  {
    for (int depth = 0; error != null && depth < 10; ++depth, error = error.getCause())
      if (error instanceof TooLargeException)
        return true;
    return false;
  }

  /** Copies |in| to |out| and fails with {@link TooLargeException} after |limit| bytes. */
  static void copy(@NonNull InputStream in, @NonNull OutputStream out, @NonNull byte[] buffer, long limit)
      throws IOException
  {
    long total = 0;
    int bytesRead;
    while ((bytesRead = in.read(buffer, 0, buffer.length)) > 0)
    {
      total += bytesRead;
      if (total > limit)
        throw new TooLargeException(limit);
      out.write(buffer, 0, bytesRead);
    }
  }

  @NonNull
  @Override
  public Response intercept(@NonNull Chain chain) throws IOException
  {
    final Response response = chain.proceed(chain.request());
    final ResponseBody body = response.body();
    if (body == null)
      return response;
    if (body.contentLength() > mLimit)
    {
      response.close();
      throw new TooLargeException(mLimit);
    }
    return response.newBuilder().body(new LimitedBody(body, mLimit)).build();
  }

  private static final class LimitedBody extends ResponseBody
  {
    @NonNull
    private final ResponseBody mBody;
    @NonNull
    private final BufferedSource mSource;

    LimitedBody(@NonNull ResponseBody body, long limit)
    {
      mBody = body;
      mSource = Okio.buffer(new ForwardingSource(body.source()) {
        private long mTotal;

        @Override
        public long read(@NonNull Buffer sink, long byteCount) throws IOException
        {
          final long n = super.read(sink, byteCount);
          if (n > 0)
            mTotal += n;
          if (mTotal > limit)
            throw new TooLargeException(limit);
          return n;
        }
      });
    }

    @Nullable
    @Override
    public MediaType contentType()
    {
      return mBody.contentType();
    }

    @Override
    public long contentLength()
    {
      return mBody.contentLength();
    }

    @NonNull
    @Override
    public BufferedSource source()
    {
      return mSource;
    }
  }
}
