package app.organicmaps.settings.server;

import android.content.Context;
import android.content.DialogInterface;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.EditText;
import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;
import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.FragmentManager;
import androidx.preference.Preference;
import app.organicmaps.BuildConfig;
import app.organicmaps.R;
import app.organicmaps.sdk.util.ServerProbe;
import app.organicmaps.sdk.util.ServerUrls;
import app.organicmaps.sdk.util.concurrency.UiThread;
import app.organicmaps.settings.BaseXmlSettingsFragment;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputLayout;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * All own servers at one place: state of each service, one address for all, setup code and a connection check. The
 * services keep their own screens, which open from here.
 */
@Keep
public class OwnServerSettingsFragment extends BaseXmlSettingsFragment
{
  private static final String KEY_SERVICE_PREFIX = "own_server_service_";

  /** Results of the last check, dropped when the settings may have changed. */
  @NonNull
  private final Map<OwnServerService, String> mResults = new EnumMap<>(OwnServerService.class);
  /** Results of an older check are ignored. */
  private int mCheckId;
  private int mChecksRunning;

  @Override
  protected int getXmlResources()
  {
    return R.xml.prefs_own_server;
  }

  @Override
  public void onCreatePreferences(Bundle bundle, String root)
  {
    super.onCreatePreferences(bundle, root);
    getPreference("own_server_paste").setOnPreferenceClickListener(p -> {
      // The clipboard is only read here, on request.
      PendingServerSetup.setLink(ServerSetupDialogFragment.clipboardText(requireContext()), true);
      showPendingSetup();
      return true;
    });
    getPreference("own_server_address").setOnPreferenceClickListener(p -> {
      showAddressDialog();
      return true;
    });
    getPreference("own_server_check").setOnPreferenceClickListener(p -> {
      check();
      return true;
    });
  }

  @Override
  public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState)
  {
    super.onViewCreated(view, savedInstanceState);
    getParentFragmentManager().setFragmentResultListener(ServerSetupDialogFragment.RESULT_CHANGED,
                                                         getViewLifecycleOwner(), (key, result) -> resetResults());
  }

  @Override
  public void onResume()
  {
    super.onResume();
    // Back from the screen of a service: its settings may have changed.
    resetResults();
    if (PendingServerSetup.isPending())
      showPendingSetup();
  }

  private void resetResults()
  {
    ++mCheckId;
    mChecksRunning = 0;
    mResults.clear();
    updateSummaries();
  }

  private void updateSummaries()
  {
    final OwnServerSettings settings = OwnServerSettings.get(requireContext());
    for (OwnServerService service : OwnServerService.values())
    {
      final String state = stateText(settings, service);
      final String result = mResults.get(service);
      getPreference(KEY_SERVICE_PREFIX + service.key).setSummary(result == null ? state : state + "\n" + result);
    }
    final Preference check = getPreference("own_server_check");
    check.setEnabled(mChecksRunning == 0);
    check.setSummary(mChecksRunning == 0 ? R.string.own_server_check_summary : R.string.own_server_check_running);
  }

  @NonNull
  private String stateText(@NonNull OwnServerSettings settings, @NonNull OwnServerService service)
  {
    final String host = String.valueOf(ServerUrls.displayHost(settings.getUrl(service)));
    switch (settings.getState(service))
    {
    case NO_TOKEN: return getString(R.string.own_server_state_no_token, host);
    case OFF: return getString(R.string.own_server_state_off, host);
    case ON: return getString(R.string.own_server_state_on, host);
    case PUBLIC_OFF: return getString(R.string.own_server_state_public_off, host);
    case PUBLIC_ON: return getString(R.string.own_server_state_public_on, host);
    default: return getString(R.string.own_server_state_none);
    }
  }

  private void showPendingSetup()
  {
    final FragmentManager manager = getParentFragmentManager();
    if (manager.isStateSaved())
      return;
    final ServerSetupDialogFragment shown =
        (ServerSetupDialogFragment) manager.findFragmentByTag(ServerSetupDialogFragment.TAG);
    if (shown != null)
    {
      if (shown.getItem() == PendingServerSetup.get())
        return;
      shown.dismiss();
    }
    new ServerSetupDialogFragment().show(manager, ServerSetupDialogFragment.TAG);
  }

  /** Not a DialogFragment: the typed token must not end up in the saved instance state. */
  private void showAddressDialog()
  {
    final Context context = requireContext();
    final View view = LayoutInflater.from(context).inflate(R.layout.dialog_own_server_address, null);
    final TextInputLayout addressLayout = view.findViewById(R.id.own_server_address_layout);
    final TextInputLayout tokenLayout = view.findViewById(R.id.own_server_token_layout);
    final EditText address = view.findViewById(R.id.own_server_address_edit);
    final EditText token = view.findViewById(R.id.own_server_token_edit);
    final AlertDialog dialog = new MaterialAlertDialogBuilder(context)
                                   .setTitle(R.string.own_server_address)
                                   .setView(view)
                                   .setNegativeButton(R.string.cancel, null)
                                   .setPositiveButton(R.string.own_server_next, null)
                                   .create();
    // Set here so that the dialog stays open on an error.
    dialog.setOnShowListener(d -> dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> {
      addressLayout.setError(null);
      tokenLayout.setError(null);
      try
      {
        PendingServerSetup.set(ServerSetup.forAddress(address.getText().toString(), token.getText().toString()));
      }
      catch (ServerSetup.InvalidSetupException e)
      {
        if (e.problem == ServerSetup.Problem.BAD_ADDRESS)
          addressLayout.setError(getString(R.string.own_server_address_invalid));
        else
          tokenLayout.setError(getString(R.string.own_server_token_invalid));
        return;
      }
      dialog.dismiss();
      showPendingSetup();
    }));
    dialog.show();
  }

  private void check()
  {
    final OwnServerSettings settings = OwnServerSettings.get(requireContext());
    final Map<OwnServerService, OwnServerSettings.Check> checks = settings.getChecks();
    resetResults();
    if (checks.isEmpty())
    {
      getPreference("own_server_check").setSummary(R.string.own_server_check_nothing);
      return;
    }
    final int id = mCheckId;
    mChecksRunning = checks.size();
    for (OwnServerService service : checks.keySet())
      mResults.put(service, getString(R.string.own_server_check_running));
    updateSummaries();

    final ServerProbe probe = new ServerProbe("BetterMaps/" + BuildConfig.VERSION_NAME);
    final ExecutorService executor = Executors.newFixedThreadPool(checks.size());
    for (Map.Entry<OwnServerService, OwnServerSettings.Check> e : checks.entrySet())
    {
      final OwnServerSettings.Check check = e.getValue();
      executor.execute(() -> {
        final ServerProbe.Result result = probe.probe(check.url, check.path, check.json, check.token);
        UiThread.run(() -> {
          if (id != mCheckId || !isAdded())
            return;
          --mChecksRunning;
          mResults.put(e.getKey(), getString(resultText(result, !check.token.isEmpty())));
          updateSummaries();
        });
      });
    }
    executor.shutdown();
  }

  @StringRes
  private static int resultText(@NonNull ServerProbe.Result result, boolean withToken)
  {
    switch (result)
    {
    case OK: return withToken ? R.string.own_server_result_ok : R.string.own_server_result_ok_no_token;
    case TOKEN_REJECTED: return R.string.own_server_result_token;
    case NOT_FOUND: return R.string.own_server_result_not_found;
    case SERVER_ERROR: return R.string.own_server_result_server_error;
    case CERTIFICATE: return R.string.own_server_result_certificate;
    default: return R.string.own_server_result_unreachable;
    }
  }
}
