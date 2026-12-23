package app.organicmaps.sdk.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * Asks an own server once whether it answers and takes the token (better-maps). The requests contain nothing but the
 * token: no position and no search.
 */
public final class ServerProbe
{
  public enum Result
  {
    /** The server answers and takes the token. */
    OK,
    TOKEN_REJECTED,
    /** Something answers, but not the service: wrong path or a redirect. */
    NOT_FOUND,
    SERVER_ERROR,
    /** The certificate is not trusted, or there is no encrypted connection. */
    CERTIFICATE,
    /** No connection or no answer in time. */
    UNREACHABLE
  }

  @NonNull
  private final OkHttpClient mClient;
  @NonNull
  private final String mUserAgent;

  public ServerProbe(@NonNull String userAgent)
  {
    mUserAgent = userAgent;
    mClient = new OkHttpClient.Builder()
                  .connectTimeout(6, TimeUnit.SECONDS)
                  .readTimeout(8, TimeUnit.SECONDS)
                  .callTimeout(12, TimeUnit.SECONDS)
                  // The token stays with the server it is for.
                  .followRedirects(false)
                  .build();
  }

  /**
   * @param url address of the service.
   * @param path appended to the address, e.g. "/v1/status"; "" to ask exactly |url|.
   * @param json body of a POST request, null for GET.
   */
  @WorkerThread
  @NonNull
  public Result probe(@NonNull String url, @NonNull String path, @Nullable String json, @NonNull String token)
  {
    String address = url.trim();
    if (!ServerUrls.isValid(address))
      return Result.UNREACHABLE;
    if (!path.isEmpty())
    {
      while (address.endsWith("/"))
        address = address.substring(0, address.length() - 1);
      if (!address.endsWith(path))
        address += path;
    }
    final HttpUrl target = HttpUrl.parse(address);
    if (target == null)
      return Result.UNREACHABLE;
    final Request.Builder request = new Request.Builder().url(target).header("User-Agent", mUserAgent);
    try
    {
      if (!token.isEmpty())
        request.header("Authorization", "Bearer " + token);
    }
    catch (IllegalArgumentException e)
    {
      // Characters that can't be in a header, so no server can know this token.
      return Result.TOKEN_REJECTED;
    }
    if (json != null)
      request.post(RequestBody.create(json, MediaType.get("application/json")));
    try (Response response = mClient.newCall(request.build()).execute())
    {
      final int code = response.code();
      // An address that only takes POST answers a plain GET with 405: it is there.
      return path.isEmpty() && code == 405 ? Result.OK : classify(code);
    }
    catch (SSLException e)
    {
      return Result.CERTIFICATE;
    }
    catch (IOException e)
    {
      return Result.UNREACHABLE;
    }
  }

  @NonNull
  private static Result classify(int code)
  {
    if (code == 401 || code == 403)
      return Result.TOKEN_REJECTED;
    if (code >= 500)
      return Result.SERVER_ERROR;
    // The services check the token first and then complain about the missing parameters, or about too many requests.
    if ((code >= 200 && code < 300) || code == 400 || code == 422 || code == 429)
      return Result.OK;
    return Result.NOT_FOUND;
  }
}
