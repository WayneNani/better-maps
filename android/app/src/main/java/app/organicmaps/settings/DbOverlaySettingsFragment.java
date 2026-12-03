package app.organicmaps.settings;

import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.widget.Toast;
import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.preference.EditTextPreference;
import androidx.preference.TwoStatePreference;
import app.organicmaps.R;
import app.organicmaps.transit.TransitServices;

/**
 * DB realtime (unofficial, better-maps). Values live in the "db_overlay" SharedPreferences, see
 * {@link DbOverlaySettings}. The token is shown as "set"/"not set" only.
 */
@Keep
public class DbOverlaySettingsFragment extends BaseXmlSettingsFragment
{
  @Override
  protected int getXmlResources()
  {
    return R.xml.prefs_db_overlay;
  }

  @Override
  public void onCreatePreferences(Bundle bundle, String root)
  {
    getPreferenceManager().setSharedPreferencesName(DbOverlaySettings.PREFS_NAME);
    super.onCreatePreferences(bundle, root);
    initEnabled();
    initUrl();
    initToken();
  }

  @NonNull
  private DbOverlaySettings settings()
  {
    return DbOverlaySettings.get(requireContext());
  }

  /** The preference stores the new value after its listener returned: apply afterwards. */
  private void applyLater()
  {
    final Context context = requireContext().getApplicationContext();
    new Handler(Looper.getMainLooper()).post(() -> TransitServices.get(context).onDbOverlaySettingsChanged());
  }

  private void initEnabled()
  {
    final TwoStatePreference pref = getPreference(DbOverlaySettings.KEY_ENABLED);
    pref.setOnPreferenceChangeListener((p, value) -> {
      if (Boolean.TRUE.equals(value) && !settings().isConfigured())
        Toast.makeText(requireContext(), R.string.db_overlay_needs_server, Toast.LENGTH_LONG).show();
      applyLater();
      return true;
    });
  }

  private void initUrl()
  {
    final EditTextPreference pref = getPreference(DbOverlaySettings.KEY_URL);
    pref.setSummaryProvider(p -> {
      final String url = settings().getUrl();
      return url.isEmpty() ? getString(R.string.routing_server_not_set) : url;
    });
    pref.setOnBindEditTextListener(editText -> {
      editText.setSingleLine(true);
      editText.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
      editText.setHint(R.string.db_overlay_url_hint);
    });
    pref.setOnPreferenceChangeListener((p, value) -> {
      final String url = value == null ? "" : value.toString().trim();
      final RoutingServerSettings.UrlProblem problem = RoutingServerSettings.checkUrl(url);
      if (problem == RoutingServerSettings.UrlProblem.INVALID)
      {
        Toast.makeText(requireContext(), R.string.routing_server_url_invalid, Toast.LENGTH_LONG).show();
        return false;
      }
      if (problem == RoutingServerSettings.UrlProblem.INSECURE)
      {
        Toast.makeText(requireContext(), R.string.routing_server_url_insecure, Toast.LENGTH_LONG).show();
        return false;
      }
      // The token belongs to the origin it was entered for; another server must not get it.
      if (settings().onUrlChanged(url))
        Toast.makeText(requireContext(), R.string.db_overlay_token_dropped, Toast.LENGTH_LONG).show();
      applyLater();
      return true;
    });
  }

  private void initToken()
  {
    final EditTextPreference pref = getPreference(DbOverlaySettings.KEY_TOKEN);
    pref.setSummaryProvider(
        p -> getString(settings().isConfigured() ? R.string.routing_server_token_set : R.string.routing_server_not_set));
    pref.setOnBindEditTextListener(editText -> {
      editText.setSingleLine(true);
      editText.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
      // Don't show the stored token again; an empty field keeps it.
      editText.setText("");
    });
    // Not persistent (prefs_db_overlay.xml): the token is stored here with its origin; the preference keeps no copy.
    pref.setOnPreferenceChangeListener((p, value) -> {
      final String token = value == null ? "" : value.toString().trim();
      if (token.isEmpty())
        return false; // Empty input keeps the stored token.
      if (!settings().setToken(token, settings().getUrl()))
      {
        Toast.makeText(requireContext(), R.string.db_overlay_needs_server, Toast.LENGTH_LONG).show();
        return false;
      }
      applyLater();
      return true;
    });
  }
}
