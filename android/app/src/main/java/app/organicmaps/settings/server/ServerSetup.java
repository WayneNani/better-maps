package app.organicmaps.settings.server;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.sdk.util.ServerUrls;
import com.google.common.io.BaseEncoding;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;

/**
 * Addresses and tokens of the user's own servers, from a setup link or typed in. Read and checked only; nothing is
 * stored before the user has agreed ({@link OwnServerSettings#apply}).
 * <p>
 * Setup link: {@code bettermaps://server-setup/1#<base64url without padding of UTF-8 JSON>} with
 * <pre>
 * {"name":"Zuhause", "url":"https://maps.example.org", "token":"…",
 *  "services":{"route":{"url":"/route"}, "traffic":{"url":"https://traffic.example.org/", "token":"…"}}}
 * </pre>
 * "url" and "token" at the top are defaults: a service address starting with "/" is appended to the common address; a
 * service without its own token gets the common one, but only if it is on the same origin as the common address.
 * Unknown keys and services are ignored. Any web page can open such a link, so everything in it is untrusted.
 */
public final class ServerSetup
{
  static final String SCHEME = "bettermaps";
  static final String LINK_PREFIX = "bettermaps://server-setup/";
  static final int VERSION = 1;
  /** Longest link; five services with own addresses and tokens need about 1500 characters. */
  static final int MAX_LINK_LENGTH = 8192;
  static final int MAX_URL_LENGTH = 512;
  static final int MAX_TOKEN_LENGTH = 512;
  static final int MAX_NAME_LENGTH = 40;

  /** Why a link or address can't be used. */
  public enum Problem
  {
    /** Not a setup link at all. */
    NOT_A_LINK,
    /** For a newer version of the app. */
    TOO_NEW,
    /** Cut off, changed or too large. */
    DAMAGED,
    /** An address that is not allowed: no https, user info etc. */
    BAD_ADDRESS,
    /** No service that this app knows. */
    EMPTY
  }

  /** Never contains the link or parts of it, so that it can be logged. */
  public static final class InvalidSetupException extends Exception
  {
    @NonNull
    public final Problem problem;

    InvalidSetupException(@NonNull Problem problem)
    {
      super(problem.name());
      this.problem = problem;
    }
  }

  /** Address and token of one service. */
  public static final class Entry
  {
    @NonNull
    public final String url;
    /** "" if the setup has none for this service. */
    @NonNull
    public final String token;

    Entry(@NonNull String url, @NonNull String token)
    {
      this.url = url;
      this.token = token;
    }

    /** Without the token. */
    @NonNull
    @Override
    public String toString()
    {
      return url + (token.isEmpty() ? " (no token)" : " (token)");
    }
  }

  @NonNull
  private final String mName;
  @NonNull
  private final Map<OwnServerService, Entry> mServices;

  private ServerSetup(@NonNull String name, @NonNull Map<OwnServerService, Entry> services)
  {
    mName = name;
    mServices = Collections.unmodifiableMap(services);
  }

  /** Name of the server for the dialog, "" if there is none. */
  @NonNull
  public String getName()
  {
    return mName;
  }

  /** The services of the setup, at least one. */
  @NonNull
  public Map<OwnServerService, Entry> getServices()
  {
    return mServices;
  }

  @NonNull
  @Override
  public String toString()
  {
    return "ServerSetup" + mServices;
  }

  /** @return whether |text| looks like a setup link, valid or not. */
  public static boolean isLink(@Nullable String text)
  {
    return text != null && text.trim().toLowerCase(Locale.ROOT).startsWith(LINK_PREFIX);
  }

  /** Reads a setup link. */
  @NonNull
  public static ServerSetup parseLink(@Nullable String link) throws InvalidSetupException
  {
    if (!isLink(link))
      throw new InvalidSetupException(Problem.NOT_A_LINK);
    final String text = link.trim();
    if (text.length() > MAX_LINK_LENGTH)
      throw new InvalidSetupException(Problem.DAMAGED);
    final int hash = text.indexOf('#');
    if (hash < 0)
      throw new InvalidSetupException(Problem.DAMAGED);
    final String version = text.substring(LINK_PREFIX.length(), hash);
    if (!version.equals(Integer.toString(VERSION)))
      throw new InvalidSetupException(version.matches("[1-9][0-9]{0,3}") ? Problem.TOO_NEW : Problem.DAMAGED);
    return fromJson(parseJson(decode(text.substring(hash + 1))));
  }

  /** All services on one server with the usual paths, as typed in by the user. */
  @NonNull
  public static ServerSetup forAddress(@Nullable String url, @Nullable String token) throws InvalidSetupException
  {
    String address = url == null ? "" : url.trim();
    if (!address.isEmpty() && !address.contains("://"))
      address = "https://" + address;
    final String base = checkBase(address);
    final String checkedToken = token == null || token.trim().isEmpty() ? "" : checkToken(token.trim());
    final Map<OwnServerService, Entry> services = new EnumMap<>(OwnServerService.class);
    for (OwnServerService service : OwnServerService.values())
      services.put(service, new Entry(checkUrl(base + service.defaultPath), checkedToken));
    return new ServerSetup("", services);
  }

  @NonNull
  private static String decode(@NonNull String payload) throws InvalidSetupException
  {
    // Some generators add the padding.
    int end = payload.length();
    while (end > 0 && payload.charAt(end - 1) == '=')
      --end;
    try
    {
      final byte[] bytes = BaseEncoding.base64Url().omitPadding().decode(payload.substring(0, end));
      return StandardCharsets.UTF_8.newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes))
          .toString();
    }
    catch (IllegalArgumentException | CharacterCodingException e)
    {
      throw new InvalidSetupException(Problem.DAMAGED);
    }
  }

  @NonNull
  private static JsonObject parseJson(@NonNull String text) throws InvalidSetupException
  {
    // Not JsonParser: it accepts more than JSON.
    try (JsonReader reader = new JsonReader(new StringReader(text)))
    {
      final JsonElement json = new Gson().getAdapter(JsonElement.class).read(reader);
      if (reader.peek() != JsonToken.END_DOCUMENT || !json.isJsonObject())
        throw new InvalidSetupException(Problem.DAMAGED);
      return json.getAsJsonObject();
    }
    catch (IOException | JsonParseException | IllegalStateException e)
    {
      throw new InvalidSetupException(Problem.DAMAGED);
    }
  }

  @NonNull
  private static ServerSetup fromJson(@NonNull JsonObject root) throws InvalidSetupException
  {
    final String commonUrl = string(root, "url");
    final String base = commonUrl == null ? null : checkBase(commonUrl);
    final String commonOrigin = base == null ? null : ServerUrls.origin(base);
    final String commonToken = token(root);

    final JsonElement list = root.get("services");
    if (list == null)
      throw new InvalidSetupException(Problem.EMPTY);
    if (!list.isJsonObject())
      throw new InvalidSetupException(Problem.DAMAGED);

    final Map<OwnServerService, Entry> services = new EnumMap<>(OwnServerService.class);
    for (OwnServerService service : OwnServerService.values())
    {
      final JsonElement element = list.getAsJsonObject().get(service.key);
      if (element == null)
        continue;
      if (!element.isJsonObject())
        throw new InvalidSetupException(Problem.DAMAGED);
      final JsonObject json = element.getAsJsonObject();
      String url = string(json, "url");
      if (url == null)
        url = service.defaultPath;
      if (url.startsWith("/"))
      {
        if (base == null || url.startsWith("//"))
          throw new InvalidSetupException(Problem.BAD_ADDRESS);
        url = base + url;
      }
      url = checkUrl(url);
      String token = token(json);
      // The common token is for the common server; no other server may get it.
      if (token == null && commonToken != null && commonOrigin != null && commonOrigin.equals(ServerUrls.origin(url)))
        token = commonToken;
      services.put(service, new Entry(url, token == null ? "" : token));
    }
    if (services.isEmpty())
      throw new InvalidSetupException(Problem.EMPTY);
    final String name = string(root, "name");
    return new ServerSetup(name == null ? "" : cleanName(name), services);
  }

  /** @return the string, null if there is none. */
  @Nullable
  private static String string(@NonNull JsonObject json, @NonNull String key) throws InvalidSetupException
  {
    final JsonElement value = json.get(key);
    if (value == null || value.isJsonNull())
      return null;
    if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
      throw new InvalidSetupException(Problem.DAMAGED);
    return value.getAsString();
  }

  @Nullable
  private static String token(@NonNull JsonObject json) throws InvalidSetupException
  {
    final String token = string(json, "token");
    return token == null || token.isEmpty() ? null : checkToken(token);
  }

  /** The common address without a trailing slash, so that paths can be appended. */
  @NonNull
  private static String checkBase(@NonNull String url) throws InvalidSetupException
  {
    String base = checkUrl(url);
    while (base.endsWith("/"))
      base = base.substring(0, base.length() - 1);
    return base;
  }

  @NonNull
  private static String checkUrl(@NonNull String url) throws InvalidSetupException
  {
    final String trimmed = url.trim();
    if (trimmed.length() > MAX_URL_LENGTH || !ServerUrls.isValid(trimmed))
      throw new InvalidSetupException(Problem.BAD_ADDRESS);
    return trimmed;
  }

  /** Tokens go into an HTTP header: visible ASCII characters only. */
  @NonNull
  private static String checkToken(@NonNull String token) throws InvalidSetupException
  {
    if (token.length() > MAX_TOKEN_LENGTH)
      throw new InvalidSetupException(Problem.DAMAGED);
    for (int i = 0; i < token.length(); ++i)
      if (token.charAt(i) <= ' ' || token.charAt(i) > '~')
        throw new InvalidSetupException(Problem.DAMAGED);
    return token;
  }

  /** One short line without control and direction characters, which could make the dialog say something else. */
  @NonNull
  private static String cleanName(@NonNull String name)
  {
    final StringBuilder sb = new StringBuilder();
    for (int i = 0; i < name.length() && sb.length() < MAX_NAME_LENGTH; ++i)
    {
      final char c = name.charAt(i);
      final int type = Character.getType(c);
      final boolean hidden = type == Character.CONTROL || type == Character.FORMAT || type == Character.LINE_SEPARATOR
                          || type == Character.PARAGRAPH_SEPARATOR || type == Character.SURROGATE
                          || type == Character.PRIVATE_USE || type == Character.UNASSIGNED;
      sb.append(hidden ? ' ' : c);
    }
    return sb.toString().replaceAll("\\s+", " ").trim();
  }
}
