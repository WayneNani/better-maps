package app.organicmaps.transit.ui;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.method.LinkMovementMethod;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.text.style.URLSpan;
import android.view.View;
import android.widget.TextView;
import androidx.annotation.ColorInt;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;
import androidx.core.content.ContextCompat;
import app.organicmaps.R;
import app.organicmaps.transit.AndroidTransitTexts;
import app.organicmaps.transit.ItineraryItem;
import app.organicmaps.transit.LineBadge;
import app.organicmaps.transit.TransitError;
import app.organicmaps.transit.TransitFormatter;
import app.organicmaps.transit.TransitTexts;
import app.organicmaps.util.ThemeUtils;
import app.organicmaps.util.UiUtils;

/** Shared view helpers for the public transport UI. */
public final class TransitViews
{
  private TransitViews() {}

  public static void bindBadge(@NonNull TextView view, @NonNull LineBadge badge)
  {
    view.setText(badge.getText());
    view.setTextColor(badge.getTextColor());
    view.setBackgroundTintList(ColorStateList.valueOf(badge.getBackgroundColor()));
    view.setContentDescription(badge.getText());
  }

  @ColorInt
  public static int lateColor(@NonNull Context context)
  {
    return ContextCompat.getColor(context, R.color.base_red);
  }

  @ColorInt
  public static int onTimeColor(@NonNull Context context)
  {
    return ContextCompat.getColor(context, R.color.base_green);
  }

  /**
   * Colors a time by its delay (red if late, green with realtime data if on time or early, default otherwise) and
   * shows the delay text ("+3") next to it.
   */
  public static void bindTime(@NonNull TextView time, @Nullable TextView delayView, @NonNull CharSequence text,
                              @NonNull TransitFormatter.Delay delay, boolean cancelled)
  {
    final Context context = time.getContext();
    time.setText(text);
    switch (delay.getStatus())
    {
    case LATE: time.setTextColor(lateColor(context)); break;
    case ON_TIME:
    case EARLY: time.setTextColor(onTimeColor(context)); break;
    default: time.setTextColor(ThemeUtils.getColor(context, android.R.attr.textColorPrimary));
    }
    setStrikeThrough(time, cancelled);
    if (delayView != null)
    {
      UiUtils.setTextAndHideIfEmpty(delayView, delay.getText());
      final TransitTexts texts = new AndroidTransitTexts(context);
      delayView.setContentDescription(switch (delay.getStatus())
      {
        case LATE -> texts.late(delay.getMinutes());
        case EARLY -> texts.early(-delay.getMinutes());
        default -> null;
      });
      delayView.setTextColor(delay.isLate() ? lateColor(context) : onTimeColor(context));
    }
  }

  /**
   * Binds the times of a connection. An arrival on another day has its weekday next to it, smaller and in a neutral
   * color, so that it is not taken for a delay. Screen readers get day and delay in words with the times.
   */
  public static void bindTimes(@NonNull TextView departure, @NonNull TextView departureDelay, @NonNull TextView arrival,
                               @NonNull TextView arrivalDelay, @NonNull ItineraryItem item)
  {
    bindTime(departure, departureDelay, item.getDeparture(), item.getDepartureDelay(), item.isCancelled());
    departure.setContentDescription(item.getDepartureSpoken());
    departureDelay.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);

    final SpannableString text = new SpannableString(item.getArrivalWithDay());
    final int start = item.getArrival().length();
    if (text.length() > start)
    {
      text.setSpan(new RelativeSizeSpan(0.8f), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
      text.setSpan(
          new ForegroundColorSpan(ThemeUtils.getColor(arrival.getContext(), android.R.attr.textColorSecondary)), start,
          text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }
    bindTime(arrival, arrivalDelay, text, item.getArrivalDelay(), item.isCancelled());
    arrival.setContentDescription(item.getArrivalSpoken());
    arrivalDelay.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
  }

  public static void setStrikeThrough(@NonNull TextView view, boolean strike)
  {
    if (strike)
      view.setPaintFlags(view.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
    else
      view.setPaintFlags(view.getPaintFlags() & ~Paint.STRIKE_THRU_TEXT_FLAG);
  }

  @StringRes
  public static int errorText(@NonNull TransitError error)
  {
    switch (error)
    {
    case NETWORK: return R.string.transit_error_network;
    case SERVER: return R.string.transit_error_server;
    case REQUEST: return R.string.transit_error_request;
    case NO_RESULTS: return R.string.transit_departures_no_stop;
    case DISABLED: return R.string.transit_error_disabled;
    default: return R.string.transit_error_unknown;
    }
  }

  /**
   * "As of 23:34" for the shown connections; bold once they are some minutes old, and red with "Offline" (or "Not
   * updated") in front after a failed refresh. Null without a time.
   */
  @Nullable
  public static CharSequence asOf(@NonNull Context context, @Nullable String updatedAt, boolean outdated,
                                  @Nullable TransitError error)
  {
    if (updatedAt == null)
      return null;
    String text = context.getString(R.string.transit_departures_updated, updatedAt);
    if (error != null)
      text = context.getString(error == TransitError.NETWORK ? R.string.transit_offline : R.string.transit_not_updated)
           + " · " + text;
    if (!outdated && error == null)
      return text;
    final SpannableString spannable = new SpannableString(text);
    spannable.setSpan(new StyleSpan(Typeface.BOLD), 0, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    if (error != null)
      spannable.setSpan(new ForegroundColorSpan(lateColor(context)), 0, text.length(),
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    return spannable;
  }

  /** "Data: Transitous and sources" (or a prefix + that), linked to the provider's sources page. */
  public static void bindAttribution(@NonNull TextView view, @Nullable CharSequence prefix,
                                     @Nullable String providerName, @Nullable String url)
  {
    if (providerName == null || url == null)
    {
      UiUtils.setTextAndHideIfEmpty(view, prefix);
      return;
    }
    final String attribution = view.getContext().getString(R.string.transit_attribution, providerName);
    final CharSequence text = prefix == null ? attribution : TextUtils.concat(prefix, " · ", attribution);
    final SpannableString spannable = new SpannableString(text);
    spannable.setSpan(new URLSpan(url), text.length() - attribution.length(), text.length(),
                      Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    view.setText(spannable);
    view.setMovementMethod(LinkMovementMethod.getInstance());
    UiUtils.show(view);
  }
}
