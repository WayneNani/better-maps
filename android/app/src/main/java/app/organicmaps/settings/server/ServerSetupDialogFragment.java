package app.organicmaps.settings.server;

import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.StyleSpan;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;
import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;
import androidx.fragment.app.DialogFragment;
import app.organicmaps.R;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import java.util.List;

/**
 * Asks before a setup is taken over: which server gets what, and what is replaced. Anybody can create a setup link, so
 * this dialog always comes first. It takes over exactly what it shows, even if another link arrived meanwhile.
 */
@Keep
public class ServerSetupDialogFragment extends DialogFragment
{
  static final String TAG = ServerSetupDialogFragment.class.getSimpleName();
  /** Fragment result after the settings have changed. */
  static final String RESULT_CHANGED = "own_server_changed";

  @Nullable
  private PendingServerSetup.Item mItem;

  @Nullable
  PendingServerSetup.Item getItem()
  {
    return mItem;
  }

  @NonNull
  @Override
  public Dialog onCreateDialog(@Nullable Bundle savedInstanceState)
  {
    final MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(requireContext());
    mItem = PendingServerSetup.get();
    if (mItem == null)
    {
      // Restored after the process was killed: the setup is gone, on purpose.
      setShowsDialog(false);
      dismissAllowingStateLoss();
      return builder.create();
    }
    if (mItem.setup == null)
    {
      return builder.setTitle(R.string.own_server_error_title)
          .setMessage(errorText(mItem.problem))
          .setPositiveButton(android.R.string.ok, (d, which) -> PendingServerSetup.clear(mItem))
          .create();
    }
    final List<OwnServerSettings.Change> changes = OwnServerSettings.get(requireContext()).getChanges(mItem.setup);
    final View view = getLayoutInflater().inflate(R.layout.dialog_server_setup, null);
    ((TextView) view.findViewById(R.id.server_setup_message)).setText(message(requireContext(), mItem.setup, changes));
    view.findViewById(R.id.server_setup_accept_on).setOnClickListener(v -> accept(mItem, true));
    view.findViewById(R.id.server_setup_accept).setOnClickListener(v -> accept(mItem, false));
    view.findViewById(R.id.server_setup_cancel).setOnClickListener(v -> {
      PendingServerSetup.clear(mItem);
      dismiss();
    });
    return builder.setTitle(R.string.own_server_dialog_title).setView(view).create();
  }

  @Override
  public void onCancel(@NonNull DialogInterface dialog)
  {
    super.onCancel(dialog);
    if (mItem != null)
      PendingServerSetup.clear(mItem);
  }

  private void accept(@NonNull PendingServerSetup.Item item, boolean enable)
  {
    if (item.setup == null)
      return;
    final Context context = requireContext();
    OwnServerSettings.get(context).apply(item.setup, enable);
    PendingServerSetup.clear(item);
    final boolean cleared = item.fromClipboard && clearClipboard(context);
    Toast
        .makeText(context, cleared ? R.string.own_server_saved_clipboard : R.string.own_server_saved, Toast.LENGTH_LONG)
        .show();
    getParentFragmentManager().setFragmentResult(RESULT_CHANGED, new Bundle());
    dismissAllowingStateLoss();
  }

  @StringRes
  static int errorText(@Nullable ServerSetup.Problem problem)
  {
    if (problem == null)
      return R.string.own_server_error_damaged;
    switch (problem)
    {
    case NOT_A_LINK: return R.string.own_server_error_clipboard;
    case TOO_NEW: return R.string.own_server_error_too_new;
    case BAD_ADDRESS: return R.string.own_server_error_address;
    case EMPTY: return R.string.own_server_error_empty;
    default: return R.string.own_server_error_damaged;
    }
  }

  @NonNull
  static CharSequence message(@NonNull Context context, @NonNull ServerSetup setup,
                              @NonNull List<OwnServerSettings.Change> changes)
  {
    boolean warn = false;
    boolean sameHost = true;
    for (OwnServerSettings.Change change : changes)
    {
      // Replacing the preset third-party traffic service is what a first setup does.
      warn |= change.differentServer && !change.replacesPublicService;
      sameHost &= change.host.equals(changes.get(0).host) && change.plainHttp == changes.get(0).plainHttp;
    }

    final SpannableStringBuilder sb = new SpannableStringBuilder();
    if (sameHost)
      bold(sb, hostLine(context, changes.get(0))).append('\n');
    if (!setup.getName().isEmpty())
      sb.append(context.getString(R.string.own_server_dialog_name, setup.getName())).append('\n');
    if (sb.length() > 0)
      sb.append('\n');
    final String trust =
        context.getString(warn ? R.string.own_server_dialog_warning : R.string.own_server_dialog_trust);
    if (warn)
      bold(sb, trust);
    else
      sb.append(trust);

    for (OwnServerSettings.Change change : changes)
    {
      sb.append("\n\n");
      bold(sb, context.getString(change.service.title));
      if (!sameHost)
        sb.append('\n').append(hostLine(context, change));
      if (change.previousHost != null)
        sb.append('\n').append(context.getString(R.string.own_server_dialog_replaces, change.previousHost));
      sb.append('\n').append(context.getString(tokenLine(change)));
      sb.append('\n').append(
          context.getString(R.string.own_server_dialog_sends, context.getString(change.service.sends)));
      if (change.enabledAlready)
        sb.append('\n').append(context.getString(R.string.own_server_dialog_enabled));
    }

    sb.append("\n\n").append(context.getString(R.string.own_server_dialog_footer));
    if (setup.getServices().containsKey(OwnServerService.IMAGERY))
      sb.append("\n\n").append(context.getString(R.string.own_server_dialog_footer_imagery));
    if (setup.getServices().containsKey(OwnServerService.DB))
      sb.append("\n\n").append(context.getString(R.string.own_server_dialog_footer_db));
    return sb;
  }

  @NonNull
  private static String hostLine(@NonNull Context context, @NonNull OwnServerSettings.Change change)
  {
    return context.getString(change.plainHttp ? R.string.own_server_dialog_host_plain : R.string.own_server_dialog_host,
                             change.host);
  }

  @StringRes
  private static int tokenLine(@NonNull OwnServerSettings.Change change)
  {
    if (change.bringsToken)
      return change.hadToken ? R.string.own_server_dialog_token_replaced : R.string.own_server_dialog_token_new;
    // The settings drop a token when the server changes.
    return change.hadToken && !change.differentServer ? R.string.own_server_dialog_token_kept
                                                      : R.string.own_server_dialog_token_missing;
  }

  @NonNull
  private static SpannableStringBuilder bold(@NonNull SpannableStringBuilder sb, @NonNull String text)
  {
    final int start = sb.length();
    sb.append(text);
    sb.setSpan(new StyleSpan(Typeface.BOLD), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    return sb;
  }

  /** The link contains the tokens: other apps shouldn't find it. Leaves anything else in the clipboard alone. */
  private static boolean clearClipboard(@NonNull Context context)
  {
    final ClipboardManager clipboard = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
    if (clipboard == null || !ServerSetup.isLink(clipboardText(context)))
      return false;
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
      clipboard.clearPrimaryClip();
    else
      clipboard.setPrimaryClip(ClipData.newPlainText("", ""));
    return true;
  }

  @Nullable
  static String clipboardText(@NonNull Context context)
  {
    final ClipboardManager clipboard = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
    final ClipData clip = clipboard == null ? null : clipboard.getPrimaryClip();
    if (clip == null || clip.getItemCount() == 0)
      return null;
    final ClipData.Item item = clip.getItemAt(0);
    // Only text and links; coerceToText() would open files of other apps.
    if (item.getText() != null)
      return item.getText().toString();
    return item.getUri() != null ? item.getUri().toString() : null;
  }
}
