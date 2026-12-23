package app.organicmaps.transit;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.sdk.transit.TransitDeparture;
import app.organicmaps.sdk.transit.TransitDepartures;
import app.organicmaps.sdk.transit.db.DbOverlayService;
import app.organicmaps.sdk.transit.provider.ProviderResult;
import app.organicmaps.sdk.transit.provider.TransitDepartureProvider;
import app.organicmaps.sdk.transit.provider.TransitProvider;
import app.organicmaps.sdk.transit.provider.TransitProviderRegistry;
import app.organicmaps.sdk.util.concurrency.AsyncResult;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Logic of the departures section in the place page, without Android dependencies. Requests are only sent with the
 * user's consent; refreshing is an explicit user action (no automatic polling).
 */
public final class TransitDeparturesPresenter
{
  public static final int LIMIT = 8;

  public interface View
  {
    void render(@NonNull DeparturesState state);
  }

  public interface ConsentSource
  {
    @NonNull
    TransitConsent.State getState();
  }

  @NonNull
  private final TransitProviderRegistry mRegistry;
  @NonNull
  private final ConsentSource mConsent;
  @NonNull
  private final TransitItemFactory mItems;
  @NonNull
  private final TransitConnectionsPresenter.Clock mClock;
  @NonNull
  private final DbOverlaySource mDbOverlay;
  @Nullable
  private DbOverlayService.Cancellable mOverlayCall;

  @Nullable
  private View mView;
  private boolean mHasPlace;
  private double mLat;
  private double mLon;
  private int mGeneration;

  @NonNull
  private DeparturesState mState = DeparturesState.HIDDEN;

  public TransitDeparturesPresenter(@NonNull TransitProviderRegistry registry, @NonNull ConsentSource consent,
                                    @NonNull TransitItemFactory items, @NonNull TransitConnectionsPresenter.Clock clock)
  {
    this(registry, consent, items, clock, DbOverlaySource.NONE);
  }

  /** @param dbOverlay lays DB data (unofficial) over the DB trains among the departures, if available. */
  public TransitDeparturesPresenter(@NonNull TransitProviderRegistry registry, @NonNull ConsentSource consent,
                                    @NonNull TransitItemFactory items, @NonNull TransitConnectionsPresenter.Clock clock,
                                    @NonNull DbOverlaySource dbOverlay)
  {
    mRegistry = registry;
    mConsent = consent;
    mItems = items;
    mClock = clock;
    mDbOverlay = dbOverlay;
  }

  public void attach(@NonNull View view)
  {
    mView = view;
    view.render(mState);
  }

  public void detach(@NonNull View view)
  {
    if (mView == view)
      mView = null;
  }

  /** Shows departures of the stop at (or nearest to) the given place. */
  public void load(double lat, double lon)
  {
    if (mHasPlace && mLat == lat && mLon == lon && mState.mStatus != DeparturesState.Status.HIDDEN
        && mState.mStatus != DeparturesState.Status.CONSENT_REQUIRED)
      return;
    mHasPlace = true;
    mLat = lat;
    mLon = lon;
    request(false);
  }

  /** Explicit refresh by the user; ignores cached data. */
  public void refresh()
  {
    if (mHasPlace)
      request(true);
  }

  /** The consent changed (e.g. the user agreed in the dialog). */
  public void onConsentChanged()
  {
    if (mHasPlace)
      request(false);
  }

  /** Not a stop any more (e.g. the place page shows something else). */
  public void clear()
  {
    ++mGeneration;
    cancelOverlay();
    mHasPlace = false;
    setState(DeparturesState.HIDDEN);
  }

  @NonNull
  public DeparturesState getState()
  {
    return mState;
  }

  private void request(boolean refresh)
  {
    final int generation = ++mGeneration;
    cancelOverlay();
    switch (mConsent.getState())
    {
    case UNDECIDED:
      setState(new DeparturesState(DeparturesState.Status.CONSENT_REQUIRED, null, Collections.emptyList(), null, false,
                                   null, providerName(null), attributionUrl(null)));
      return;
    case DECLINED: setState(DeparturesState.HIDDEN); return;
    case GRANTED: break;
    }

    if (!mRegistry.isDeparturesAvailable())
    {
      setState(DeparturesState.HIDDEN);
      return;
    }

    final boolean keepContent = refresh && mState.mStatus == DeparturesState.Status.CONTENT;
    if (keepContent)
    {
      // An error of the last refresh stays until this one succeeds.
      final DeparturesState state =
          new DeparturesState(DeparturesState.Status.CONTENT, mState.mStopName, mState.mItems, mState.mError, true,
                              mState.mUpdatedAt, mState.mProviderName, mState.mAttributionUrl);
      state.mDbUsed = mState.mDbUsed;
      setState(state);
    }
    else
      setState(new DeparturesState(DeparturesState.Status.LOADING, null, Collections.emptyList(), null, false, null,
                                   providerName(null), attributionUrl(null)));

    final AsyncResult<ProviderResult<TransitDepartures>> result =
        refresh ? mRegistry.refreshDeparturesNear(mLat, mLon, LIMIT) : mRegistry.departuresNear(mLat, mLon, LIMIT);
    result.onSuccess(value -> {
      if (generation == mGeneration)
        onLoaded(generation, value);
    });
    result.onFailure(error -> {
      if (generation == mGeneration)
        onFailed(error);
    });
  }

  private void onLoaded(int generation, @NonNull ProviderResult<TransitDepartures> result)
  {
    show(result.getValue(), result.getProvider(), false);
    final DbOverlayService db = mDbOverlay.get();
    if (db != null)
      mOverlayCall = db.departures(result.getValue(), overlaid -> {
        if (generation == mGeneration)
          show(overlaid, result.getProvider(), true);
      });
  }

  private void cancelOverlay()
  {
    if (mOverlayCall != null)
      mOverlayCall.cancel();
    mOverlayCall = null;
  }

  private void show(@NonNull TransitDepartures departures, @Nullable TransitProvider provider, boolean db)
  {
    final List<DepartureItem> items = new ArrayList<>();
    for (TransitDeparture departure : departures.getDepartures())
      items.add(mItems.departure(departure));
    final String stopName = departures.getStop().getName().isEmpty() ? null : departures.getStop().getName();
    final DeparturesState state =
        new DeparturesState(items.isEmpty() ? DeparturesState.Status.EMPTY : DeparturesState.Status.CONTENT, stopName,
                            items, null, false, mItems.getFormatter().formatDeviceTime(mClock.now()),
                            providerName(provider), attributionUrl(provider));
    state.mDbUsed = db;
    setState(state);
  }

  private void onFailed(@NonNull Throwable error)
  {
    final TransitError kind = TransitError.from(error);
    if (kind == TransitError.DISABLED)
    {
      setState(DeparturesState.HIDDEN);
      return;
    }
    // A failed refresh: the old departures with their time and the error, instead of nothing.
    if (mState.mStatus == DeparturesState.Status.CONTENT && kind != TransitError.NO_RESULTS)
    {
      final DeparturesState state =
          new DeparturesState(DeparturesState.Status.CONTENT, mState.mStopName, mState.mItems, kind, false,
                              mState.mUpdatedAt, mState.mProviderName, mState.mAttributionUrl);
      state.mDbUsed = mState.mDbUsed;
      setState(state);
      return;
    }
    // No stop near the place: nothing to show, but say so instead of hiding silently.
    setState(new DeparturesState(
        kind == TransitError.NO_RESULTS ? DeparturesState.Status.EMPTY : DeparturesState.Status.ERROR, null,
        Collections.emptyList(), kind, false, null, providerName(null), attributionUrl(null)));
  }

  @Nullable
  private TransitProvider provider(@Nullable TransitProvider used)
  {
    if (used != null)
      return used;
    for (TransitProvider provider : mRegistry.getProviders())
      if (provider instanceof TransitDepartureProvider && provider.isEnabled())
        return provider;
    return null;
  }

  @Nullable
  private String providerName(@Nullable TransitProvider used)
  {
    final TransitProvider provider = provider(used);
    return provider != null ? provider.getName() : null;
  }

  @Nullable
  private String attributionUrl(@Nullable TransitProvider used)
  {
    final TransitProvider provider = provider(used);
    return provider != null ? provider.getAttributionUrl() : null;
  }

  private void setState(@NonNull DeparturesState state)
  {
    mState = state;
    if (mView != null)
      mView.render(state);
  }
}
