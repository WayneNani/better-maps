package app.organicmaps.sdk.transit.db;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import app.organicmaps.sdk.util.ResponseSizeLimit;
import app.organicmaps.sdk.util.concurrency.AsyncResult;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import okhttp3.Callback;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * HTTP client of the DB overlay server. The token goes into the Authorization header of requests to the configured
 * server only (the caller binds it to the server's origin) and is never logged. Results are delivered on the given
 * executor; a cancelled call never completes.
 */
public final class DbOverlayClient implements DbOverlayApi
{
  private static final long MAX_BODY = 4L << 20;

  @NonNull
  private final HttpUrl mBase;
  @NonNull
  private final String mToken;
  @NonNull
  private final String mUserAgent;
  @NonNull
  private final OkHttpClient mHttp;
  @NonNull
  private final Executor mExecutor;

  /**
   * @param baseUrl e.g. "https://maps.example.org/db" or "http://10.0.2.2:18500"; the paths /v1/… are appended.
   * @throws IllegalArgumentException if the URL is not http(s).
   */
  public DbOverlayClient(@NonNull String baseUrl, @NonNull String token, @NonNull String userAgent,
                         @NonNull Executor executor)
  {
    this(baseUrl, token, userAgent, executor, new OkHttpClient.Builder());
  }

  @VisibleForTesting
  DbOverlayClient(@NonNull String baseUrl, @NonNull String token, @NonNull String userAgent,
                  @NonNull Executor executor, @NonNull OkHttpClient.Builder builder)
  {
    String url = baseUrl.trim();
    while (url.endsWith("/"))
      url = url.substring(0, url.length() - 1);
    final HttpUrl base = HttpUrl.parse(url);
    if (base == null)
      throw new IllegalArgumentException("Invalid URL");
    mBase = base;
    mToken = token;
    mUserAgent = userAgent;
    mExecutor = executor;
    // Connections between the app's screens are short; an answer older than this is not worth waiting for.
    mHttp = builder.connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .callTimeout(20, TimeUnit.SECONDS)
                .followRedirects(false)
                .addInterceptor(new ResponseSizeLimit(MAX_BODY))
                .build();
  }

  @NonNull
  @Override
  public DbOverlayApi.Call<DbData.Departures> departures(@NonNull StopQuery stop, @NonNull Instant when, int minutes)
  {
    final HttpUrl.Builder url = url("departures", stop);
    url.addQueryParameter("when", format(when));
    url.addQueryParameter("duration", String.valueOf(Math.max(1, Math.min(60, minutes))));
    return send(url.build(), DbData::departuresFromJson);
  }

  @NonNull
  @Override
  public DbOverlayApi.Call<DbData.Trip> trip(@NonNull String number, @Nullable String category, @Nullable String date,
                                             @NonNull Instant time, @NonNull StopQuery stop)
  {
    final HttpUrl.Builder url = url("trip", stop);
    url.addQueryParameter("number", number);
    if (category != null)
      url.addQueryParameter("category", category);
    if (date != null)
      url.addQueryParameter("date", date);
    url.addQueryParameter("time", format(time));
    return send(url.build(), DbData::tripFromJson);
  }

  @NonNull
  private HttpUrl.Builder url(@NonNull String endpoint, @NonNull StopQuery stop)
  {
    final HttpUrl.Builder url = mBase.newBuilder().addPathSegment("v1").addPathSegment(endpoint);
    if (!stop.name.trim().isEmpty())
      url.addQueryParameter("name", stop.name.trim());
    if (!Double.isNaN(stop.lat) && !Double.isNaN(stop.lon))
    {
      url.addQueryParameter("lat", String.format(Locale.ROOT, "%.5f", stop.lat));
      url.addQueryParameter("lon", String.format(Locale.ROOT, "%.5f", stop.lon));
    }
    return url;
  }

  @NonNull
  static String format(@NonNull Instant time)
  {
    return OffsetDateTime.ofInstant(time, ZoneOffset.UTC).toString();
  }

  private interface Parser<T>
  {
    @NonNull
    T parse(@NonNull JsonObject json);
  }

  @NonNull
  private <T> DbOverlayApi.Call<T> send(@NonNull HttpUrl url, @NonNull Parser<T> parser)
  {
    final AsyncResult<T> result = new AsyncResult<>(mExecutor);
    final Request request = new Request.Builder()
                                .url(url)
                                .header("Authorization", "Bearer " + mToken)
                                .header("User-Agent", mUserAgent)
                                .header("Accept", "application/json")
                                .get()
                                .build();
    final okhttp3.Call call = mHttp.newCall(request);
    call.enqueue(new Callback() {
      @Override
      public void onFailure(@NonNull okhttp3.Call c, @NonNull IOException e)
      {
        if (!c.isCanceled())
          result.fail(new DbOverlayException(DbOverlayException.Kind.FAILED, 0, 0, "Network error", e));
      }

      @Override
      public void onResponse(@NonNull okhttp3.Call c, @NonNull Response response)
      {
        try (ResponseBody body = response.body())
        {
          if (c.isCanceled())
            return;
          if (!response.isSuccessful())
          {
            final int code = response.code();
            result.fail(new DbOverlayException(DbOverlayException.kindOf(code), code, retryAfter(response),
                                               "HTTP " + code, null));
            return;
          }
          if (body == null)
            throw new IOException("Missing body");
          final JsonElement json = JsonParser.parseString(body.string());
          if (!json.isJsonObject())
            throw new IOException("Not a JSON object");
          result.complete(parser.parse(json.getAsJsonObject()));
        }
        catch (IOException | RuntimeException e)
        {
          if (!c.isCanceled())
            result.fail(new DbOverlayException(DbOverlayException.Kind.FAILED, response.code(), 0,
                                               "Invalid answer", e));
        }
      }
    });
    return new DbOverlayApi.Call<T>() {
      @NonNull
      @Override
      public AsyncResult<T> result()
      {
        return result;
      }

      @Override
      public void cancel()
      {
        call.cancel();
      }
    };
  }

  private static long retryAfter(@NonNull Response response)
  {
    final String value = response.header("Retry-After");
    if (value == null)
      return 0;
    try
    {
      return Math.max(0, Long.parseLong(value.trim()));
    }
    catch (NumberFormatException e)
    {
      return 0;
    }
  }
}
