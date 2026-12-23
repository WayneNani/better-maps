package app.organicmaps.transit;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.sdk.transit.TransitItinerary;
import app.organicmaps.sdk.transit.TransitLeg;
import app.organicmaps.sdk.transit.TransitLocation;
import app.organicmaps.sdk.transit.TransitPlace;
import app.organicmaps.sdk.transit.TransitPlan;
import app.organicmaps.sdk.transit.TransitRoutingOptions;
import app.organicmaps.sdk.transit.db.DbOverlayService;
import app.organicmaps.sdk.transit.provider.ProviderResult;
import app.organicmaps.sdk.transit.provider.TransitPlanRequest;
import app.organicmaps.sdk.transit.provider.TransitProvider;
import app.organicmaps.sdk.transit.provider.TransitProviderRegistry;
import app.organicmaps.sdk.transit.provider.TransitRoutingProvider;
import app.organicmaps.sdk.util.concurrency.Debouncer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Logic of the connection list and detail view of the online public transport planner, without Android
 * dependencies. All methods must be called on one thread (the main thread); provider results are expected on it.
 * <p>
 * New queries are debounced, so that quick changes of start, destination or time cause one request only. Paging
 * ("earlier"/"later") and "try again" are explicit user actions and run immediately. Results of outdated queries are
 * ignored. Nothing is retried automatically.
 * <p>
 * The connections are shown as a list or as a time grid. Each search starts in the default view from the settings;
 * the user can switch for the running search, and returns to that view from the detail view.
 * <p>
 * The detail view can also show a saved connection ({@link #showSaved}) without any query; the connection in the
 * detail view can be saved or removed from the saved connections ({@link #toggleSaved}).
 */
public final class TransitConnectionsPresenter
{
  /** Delay before a new query is sent. */
  public static final long DEBOUNCE_MS = 400;
  /** "Depart now" is refreshed this often while it is visible (a community server: no more than needed). */
  public static final long AUTO_REFRESH_SECONDS = 90;
  /** Longest pause between automatic refreshes after failures. */
  public static final long MAX_AUTO_REFRESH_SECONDS = 600;
  /** Data this old counts as outdated in the view. */
  public static final long OUTDATED_SECONDS = 120;
  /** A refresh by the user this soon after the last answer is skipped. */
  static final long MIN_REFRESH_SECONDS = 10;

  public interface View
  {
    void render(@NonNull ConnectionsState state);
  }

  /** Draws the selected connection on the map. */
  public interface RouteDisplay
  {
    void show(@NonNull TransitItinerary itinerary);

    void clear();
  }

  /** Notified when the first page of a query has finished (successfully or not). */
  public interface Listener
  {
    void onQueryFinished(boolean success);
  }

  public interface OptionsSource
  {
    @NonNull
    TransitRoutingOptions getOptions();
  }

  public interface Clock
  {
    @NonNull
    Instant now();
  }

  public interface DefaultViewSource
  {
    @NonNull
    ConnectionsState.ViewMode getDefaultViewMode();
  }

  @NonNull
  private final TransitProviderRegistry mRegistry;
  @NonNull
  private final OptionsSource mOptions;
  @NonNull
  private final TransitItemFactory mItems;
  @NonNull
  private final Debouncer mDebouncer;
  @NonNull
  private final Clock mClock;
  @NonNull
  private final RouteDisplay mRouteDisplay;
  @NonNull
  private final DefaultViewSource mDefaultView;
  @NonNull
  private final SavedConnectionsStore mSavedStore;
  @NonNull
  private final LegChoices mChoices;
  // The connection on the map, to draw a changed one again.
  @Nullable
  private TransitItinerary mDisplayed;

  @Nullable
  private View mView;
  @Nullable
  private Listener mListener;

  @Nullable
  private TransitLocation mFrom;
  @Nullable
  private TransitLocation mTo;
  @NonNull
  private String mFromName = "";
  @NonNull
  private String mToName = "";
  @Nullable
  private Instant mTime;
  private boolean mArriveBy;
  @Nullable
  private TransitPlanRequest mRequest;

  // Incremented for every new query; results of older queries are dropped.
  private int mGeneration;
  private boolean mLoading;
  private boolean mLoadingEarlier;
  private boolean mLoadingLater;
  @Nullable
  private TransitError mError;
  @Nullable
  private TransitError mPagingError;
  // Which page failed, for retry().
  private boolean mFailedPageEarlier;

  @NonNull
  private final List<TransitItinerary> mItineraries = new ArrayList<>();
  @NonNull
  private final List<TransitItinerary> mDirect = new ArrayList<>();
  @Nullable
  private String mPreviousCursor;
  @Nullable
  private String mNextCursor;
  @Nullable
  private TransitProvider mProvider;

  // Index into getAllItineraries() of the connection in the detail view, -1 for the list.
  private int mSelected = -1;
  @NonNull
  private final Set<Integer> mExpandedLegs = new HashSet<>();
  // The saved connection in the detail view, null for searched connections.
  @Nullable
  private SavedConnection mSaved;
  // View chosen by the user for the running search; null for the default from the settings.
  @Nullable
  private ConnectionsState.ViewMode mViewMode;
  // DB realtime (unofficial): laid over the found connections when available.
  @NonNull
  private DbOverlaySource mDbOverlay = DbOverlaySource.NONE;
  @NonNull
  private final List<DbOverlayService.Cancellable> mOverlayCalls = new ArrayList<>();

  // Refreshing the running search: when the shown data came, and the attempts since then.
  @Nullable
  private Instant mUpdatedAt;
  @Nullable
  private Instant mRefreshTriedAt;
  private boolean mRefreshing;
  private int mFailedRefreshes;
  @Nullable
  private TransitError mRefreshError;
  // Connections of earlier pages, asked for by the user: they stay although they have departed.
  @NonNull
  private final Set<String> mEarlierKeys = new HashSet<>();
  // Fresh connections that wait for DB data -> the shown one with the DB data of before, to avoid flicker.
  @NonNull
  private final Map<TransitItinerary, TransitItinerary> mAwaitingDb = new IdentityHashMap<>();

  public TransitConnectionsPresenter(@NonNull TransitProviderRegistry registry, @NonNull OptionsSource options,
                                     @NonNull TransitItemFactory items, @NonNull Debouncer debouncer,
                                     @NonNull Clock clock, @NonNull RouteDisplay routeDisplay,
                                     @NonNull DefaultViewSource defaultView, @NonNull SavedConnectionsStore savedStore)
  {
    mRegistry = registry;
    mOptions = options;
    mItems = items;
    mDebouncer = debouncer;
    mClock = clock;
    mRouteDisplay = routeDisplay;
    mDefaultView = defaultView;
    mSavedStore = savedStore;
    mChoices = new LegChoices(registry, options, clock, new LegChoices.Host() {
      @Nullable
      @Override
      public String providerId()
      {
        return TransitConnectionsPresenter.this.providerId();
      }

      @Nullable
      @Override
      public TransitLocation origin()
      {
        return mFrom;
      }

      @Nullable
      @Override
      public TransitLocation destination()
      {
        return mTo;
      }

      @Override
      public void onChanged(@NonNull String key)
      {
        onChoicesChanged();
      }
    });
    // E.g. a connection was removed in the list of saved connections.
    mSavedStore.addListener(this::render);
  }

  public void attach(@NonNull View view)
  {
    mView = view;
    render();
  }

  public void detach(@NonNull View view)
  {
    if (mView == view)
      mView = null;
  }

  public void setListener(@Nullable Listener listener)
  {
    mListener = listener;
  }

  /** Lays DB data over the found connections (if the source has a service). */
  public void setDbOverlay(@NonNull DbOverlaySource source)
  {
    mDbOverlay = source;
  }

  /** Starts a new query between two places (debounced). The selected time is kept. */
  public void search(@NonNull TransitLocation from, @NonNull TransitLocation to)
  {
    search(from, to, "", "");
  }

  /**
   * @param fromName name of the start for saved connections, e.g. "Hauptbahnhof"; empty if unknown (e.g. the own
   *     position), then the first stop is used.
   */
  public void search(@NonNull TransitLocation from, @NonNull TransitLocation to, @NonNull String fromName,
                     @NonNull String toName)
  {
    // Another start or destination is a new search: back to the default view.
    if (!from.equals(mFrom) || !to.equals(mTo))
      mViewMode = null;
    mFrom = from;
    mTo = to;
    mFromName = fromName;
    mToName = toName;
    startQuery(true);
  }

  @NonNull
  public ConnectionsState.ViewMode getViewMode()
  {
    return mViewMode != null ? mViewMode : mDefaultView.getDefaultViewMode();
  }

  /** Switches between list and time grid for the running search. */
  public void setViewMode(@NonNull ConnectionsState.ViewMode mode)
  {
    if (getViewMode() == mode && mViewMode != null)
      return;
    mViewMode = mode;
    render();
  }

  /**
   * Shows a saved connection in the detail view and on the map, without a query. {@link #back()} closes it,
   * {@link #searchAgain()} searches between the same places (at its time if still ahead, otherwise now).
   */
  public void showSaved(@NonNull SavedConnection saved)
  {
    mDebouncer.cancel();
    ++mGeneration;
    resetResults();
    mRequest = null;
    mLoading = false;
    mError = null;
    mFrom = saved.getFrom();
    mTo = saved.getTo();
    mFromName = saved.getFromName();
    mToName = saved.getToName();
    mTime = null;
    mArriveBy = false;
    mViewMode = null;
    mSaved = saved;
    display(saved.getItinerary());
    render();
    if (mListener != null)
      mListener.onQueryFinished(true);
  }

  /** True if the detail view shows a saved connection. */
  public boolean isShowingSaved()
  {
    return mSaved != null;
  }

  /**
   * Searches connections between the places of the shown saved connection: departing at its time if it is still
   * ahead (e.g. saved for next Friday), otherwise departing now.
   */
  public void searchAgain()
  {
    if (mSaved == null)
      return;
    final Instant start = mSaved.getItinerary().getStartTime();
    mTime = start.isAfter(mClock.now()) ? start : null;
    mArriveBy = false;
    startQuery(false);
  }

  /** Saves the connection in the detail view, or removes it if it is saved already. */
  public void toggleSaved()
  {
    final TransitItinerary itinerary = getSelectedItinerary();
    if (itinerary == null)
      return;
    final String key = TransitItemFactory.key(itinerary);
    if (mSavedStore.contains(key))
    {
      mSavedStore.remove(key);
      return;
    }
    final TransitLocation from = coordinates(mFrom, firstPlace(itinerary));
    final TransitLocation to = coordinates(mTo, lastPlace(itinerary));
    if (from == null || to == null)
      return;
    mSavedStore.save(itinerary, placeName(mFromName, itinerary, true), placeName(mToName, itinerary, false), from, to);
  }

  /**
   * @param time departure time, or arrival time if {@code arriveBy}; null for now.
   */
  public void setTime(@Nullable Instant time, boolean arriveBy)
  {
    if (Objects.equals(mTime, time) && mArriveBy == arriveBy && mSaved == null)
      return;
    mTime = time;
    mArriveBy = arriveBy;
    if (hasQuery())
      startQuery(true);
    else
      render();
  }

  @Nullable
  public Instant getTime()
  {
    return mTime;
  }

  public boolean isArriveBy()
  {
    return mArriveBy;
  }

  /** Settings changed: query again if a query is shown. */
  public void onOptionsChanged()
  {
    if (hasQuery() && mSaved == null)
      startQuery(true);
  }

  /** Refreshes the shown connections on the user's request, keeping list, selection and changes. */
  public void refresh()
  {
    if (mError != null)
    {
      retry();
      return;
    }
    // Asked again right away: there is nothing newer, do not bother the server.
    if (!canRefresh()
        || (mRefreshError == null && mUpdatedAt != null && secondsSince(mUpdatedAt) < MIN_REFRESH_SECONDS))
      return;
    mChoices.close(true);
    sendRefresh();
  }

  /**
   * Call regularly while the connections are visible and the app is in the foreground: "depart now" stays now. Drops
   * departed connections and refreshes from time to time (less often after failures), but changes nothing while the
   * user looks at other departures of a ride.
   *
   * @param busy the user is moving something, e.g. dragging the sheet.
   */
  public void onTick(boolean busy)
  {
    if (busy || !canRefresh() || mUpdatedAt == null || mChoices.getSession() != null)
      return;
    dropDeparted();
    // Also updates "as of" once the data gets old.
    render();
    if (mTime != null || mArriveBy)
      return;
    final long interval = Math.min(MAX_AUTO_REFRESH_SECONDS, AUTO_REFRESH_SECONDS << Math.min(mFailedRefreshes, 4));
    if (secondsSince(mRefreshTriedAt != null ? mRefreshTriedAt : mUpdatedAt) >= interval)
      sendRefresh();
  }

  private boolean canRefresh()
  {
    return hasQuery() && mSaved == null && mRequest != null && mError == null && !mLoading && !mRefreshing
 && !mLoadingEarlier && !mLoadingLater;
  }

  private long secondsSince(@NonNull Instant time)
  {
    return mClock.now().getEpochSecond() - time.getEpochSecond();
  }

  private void sendRefresh()
  {
    final int generation = mGeneration;
    mRefreshing = true;
    mRefreshTriedAt = mClock.now();
    render();
    mRegistry.refreshPlan(mRequest, providerId())
        .onSuccess(result -> {
          if (generation == mGeneration)
            onRefreshed(result.getValue());
        })
        .onFailure(error -> {
          if (generation != mGeneration)
            return;
          mRefreshing = false;
          mRefreshError = TransitError.from(error);
          ++mFailedRefreshes;
          dropDeparted();
          render();
        });
  }

  private void onRefreshed(@NonNull TransitPlan plan)
  {
    mRefreshing = false;
    mRefreshError = null;
    mFailedRefreshes = 0;
    // The user opened the other departures of a ride or loads another page meanwhile: that is based on what is shown.
    if (mChoices.getSession() != null || mLoadingEarlier || mLoadingLater)
    {
      render();
      return;
    }
    for (DbOverlayService.Cancellable call : mOverlayCalls)
      call.cancel();
    mOverlayCalls.clear();
    final Set<TransitItinerary> waited = Collections.newSetFromMap(new IdentityHashMap<>());
    waited.addAll(mAwaitingDb.values());
    mAwaitingDb.clear();
    final boolean db = mDbOverlay.get() != null;

    final TransitItinerary selected = selectedOriginal();
    final TransitItinerary[] nowSelected = {selected};
    final ConnectionsMerge merge = ConnectionsMerge.merge(
        mItineraries, plan.getItineraries(),
        old
        -> old == selected || mChoices.getChange(old) != null || mEarlierKeys.contains(ConnectionsMerge.key(old)),
        (old, update) -> {
          if (mChoices.getChange(old) != null)
            return old;
          // Once: if DB does not answer, the next refresh shows the timetable's data.
          if (db && hasDbData(old) && !waited.contains(old))
          {
            mAwaitingDb.put(update, old);
            return old;
          }
          if (old == selected)
            nowSelected[0] = update;
          return update;
        });
    // The legs of the open connection are known by their index.
    if (selected != null && nowSelected[0].getLegs().size() != selected.getLegs().size())
      mExpandedLegs.clear();
    mItineraries.clear();
    mItineraries.addAll(merge.mItineraries);
    if (indexOf(mDirect, selected) < 0)
    {
      mDirect.clear();
      mDirect.addAll(plan.getDirect());
    }
    if (!merge.mKeepsEarlier)
      mPreviousCursor = plan.getPreviousPageCursor();
    if (!merge.mKeepsLater)
      mNextCursor = plan.getNextPageCursor();
    reselect(nowSelected[0]);
    mUpdatedAt = mClock.now();
    // Known DB data comes at once, before the list is drawn.
    final View view = mView;
    mView = null;
    overlay(plan.getItineraries());
    mView = view;
    // The map shows the same rides already; drawing them again would move it.
    if (mSelected >= 0)
      mDisplayed = getSelectedItinerary();
    render();
  }

  /** Connections of a search for now whose first vehicle is gone; the open one stays, and one is always left. */
  private void dropDeparted()
  {
    if (mTime != null || mArriveBy || mChoices.getSession() != null)
      return;
    final Instant now = mClock.now();
    final TransitItinerary selected = selectedOriginal();
    final List<TransitItinerary> left = new ArrayList<>();
    for (TransitItinerary itinerary : mItineraries)
    {
      final Instant departure = ConnectionsMerge.departure(itinerary);
      if (itinerary == selected || departure == null || !departure.isBefore(now)
          || mChoices.getChange(itinerary) != null || mEarlierKeys.contains(ConnectionsMerge.key(itinerary)))
        left.add(itinerary);
    }
    if (left.isEmpty() || left.size() == mItineraries.size())
      return;
    mItineraries.clear();
    mItineraries.addAll(left);
    reselect(selected);
  }

  private static boolean hasDbData(@NonNull TransitItinerary itinerary)
  {
    for (TransitLeg leg : itinerary.getLegs())
      if (leg.getRealtimeSource() != null)
        return true;
    return false;
  }

  /** The selected connection as it was found, null in the list. */
  @Nullable
  private TransitItinerary selectedOriginal()
  {
    final List<TransitItinerary> all = getAllItineraries();
    return mSelected >= 0 && mSelected < all.size() ? all.get(mSelected) : null;
  }

  private void reselect(@Nullable TransitItinerary selected)
  {
    if (selected != null)
      mSelected = indexOf(getAllItineraries(), selected);
  }

  /** Explicit retry after an error: repeats the failed query or page. */
  public void retry()
  {
    if (!hasQuery() || mSaved != null)
      return;
    if (mError != null || mRequest == null)
    {
      startQuery(false);
      return;
    }
    if (mPagingError != null)
    {
      mPagingError = null;
      if (mFailedPageEarlier)
        loadEarlier();
      else
        loadLater();
    }
  }

  public void loadEarlier()
  {
    if (mRequest == null || mPreviousCursor == null || mLoading || mLoadingEarlier)
      return;
    mLoadingEarlier = true;
    mPagingError = null;
    render();
    final int generation = mGeneration;
    mRegistry.plan(mRequest.withPageCursor(mPreviousCursor), providerId())
        .onSuccess(result -> {
          if (generation != mGeneration)
            return;
          mLoadingEarlier = false;
          final TransitPlan plan = result.getValue();
          mPreviousCursor = plan.getPreviousPageCursor();
          final List<TransitItinerary> earlier = newItineraries(plan.getItineraries());
          for (TransitItinerary itinerary : earlier)
            mEarlierKeys.add(ConnectionsMerge.key(itinerary));
          mItineraries.addAll(0, earlier);
          // The user may have opened a connection meanwhile.
          if (mSelected >= 0)
            mSelected += earlier.size();
          render();
          overlay(earlier);
        })
        .onFailure(error -> {
          if (generation != mGeneration)
            return;
          mLoadingEarlier = false;
          mPagingError = TransitError.from(error);
          mFailedPageEarlier = true;
          render();
        });
  }

  public void loadLater()
  {
    if (mRequest == null || mNextCursor == null || mLoading || mLoadingLater)
      return;
    mLoadingLater = true;
    mPagingError = null;
    render();
    final int generation = mGeneration;
    mRegistry.plan(mRequest.withPageCursor(mNextCursor), providerId())
        .onSuccess(result -> {
          if (generation != mGeneration)
            return;
          mLoadingLater = false;
          final TransitPlan plan = result.getValue();
          mNextCursor = plan.getNextPageCursor();
          final List<TransitItinerary> later = newItineraries(plan.getItineraries());
          mItineraries.addAll(later);
          render();
          overlay(later);
        })
        .onFailure(error -> {
          if (generation != mGeneration)
            return;
          mLoadingLater = false;
          mPagingError = TransitError.from(error);
          mFailedPageEarlier = false;
          render();
        });
  }

  /** Opens the detail view of a connection and shows it on the map. */
  public void select(int index)
  {
    final List<TransitItinerary> all = getAllItineraries();
    if (mSaved != null || index < 0 || index >= all.size())
      return;
    mSelected = index;
    mExpandedLegs.clear();
    mChoices.close(false);
    display(mChoices.current(all.get(index)));
    render();
  }

  /**
   * Back from the detail view to the list or time grid. A saved connection is closed completely (there is no list).
   *
   * @return false if the list was shown already.
   */
  public boolean back()
  {
    if (mSaved != null)
    {
      clear();
      return true;
    }
    if (mSelected < 0)
      return false;
    mSelected = -1;
    mExpandedLegs.clear();
    mChoices.close(false);
    clearDisplay();
    render();
    return true;
  }

  /** Shows or hides the intermediate stops of a leg in the detail view. */
  public void toggleStops(int legIndex)
  {
    if (getSelectedItinerary() == null)
      return;
    if (!mExpandedLegs.remove(legIndex))
      mExpandedLegs.add(legIndex);
    render();
  }

  /**
   * Shows the other departures of a ride of a connection in the list or time grid, or hides them if they are shown.
   * Sends one request unless they are known already.
   *
   * @param legIndex index of the ride in the shown connection's legs.
   */
  public void toggleAlternatives(int connection, int legIndex)
  {
    final List<TransitItinerary> all = getAllItineraries();
    if (mSaved != null || connection < 0 || connection >= all.size())
      return;
    mChoices.toggle(all.get(connection), legIndex);
  }

  /** Shows or hides the other departures of a ride of the connection in the detail view. */
  public void toggleAlternatives(int legIndex)
  {
    if (mSelected >= 0)
      toggleAlternatives(mSelected, legIndex);
  }

  /** Uses another departure of the open ride ({@link AlternativesItem#getChips()}). */
  public void chooseAlternative(int chipIndex)
  {
    mChoices.choose(chipIndex);
  }

  /** Hides the other departures; a running request is ignored. */
  public void closeAlternatives()
  {
    mChoices.close(true);
  }

  /** Back to a connection as it was found. */
  public void undoChange(int connection)
  {
    final List<TransitItinerary> all = getAllItineraries();
    if (connection >= 0 && connection < all.size())
      mChoices.undo(all.get(connection));
  }

  /** Back to the connection in the detail view as it was found. */
  public void undoChange()
  {
    undoChange(mSelected);
  }

  /** Forgets everything, e.g. when route planning is closed. */
  public void clear()
  {
    mDebouncer.cancel();
    ++mGeneration;
    final boolean hadSelection = mSelected >= 0 || mSaved != null;
    mSaved = null;
    mViewMode = null;
    mFrom = null;
    mTo = null;
    mFromName = "";
    mToName = "";
    mRequest = null;
    resetResults();
    mLoading = false;
    mError = null;
    if (hadSelection)
      clearDisplay();
    render();
  }

  /** Draws the shown connection again, e.g. to fit it into a map area that has changed. */
  public void refreshRouteDisplay()
  {
    final TransitItinerary itinerary = getSelectedItinerary();
    if (itinerary != null)
      display(itinerary);
  }

  /** The selected connection, null in the list. */
  @Nullable
  public TransitItinerary getSelectedItinerary()
  {
    if (mSaved != null)
      return mSaved.getItinerary();
    final List<TransitItinerary> all = getAllItineraries();
    return mSelected >= 0 && mSelected < all.size() ? mChoices.current(all.get(mSelected)) : null;
  }

  public boolean hasQuery()
  {
    return mFrom != null && mTo != null;
  }

  @NonNull
  public ConnectionsState getState()
  {
    final Instant now = mClock.now();
    final String timeLabel = mItems.getFormatter().formatQueryTime(mTime, mArriveBy, now);
    final ConnectionsState.ViewMode viewMode = getViewMode();
    if (!hasQuery())
      return new ConnectionsState(ConnectionsState.Screen.NONE, timeLabel, mArriveBy, false, false, false, null, null,
                                  Collections.emptyList(), false, false, null, Collections.emptyList(), providerName(),
                                  attributionUrl(), viewMode, false, false, false, null, now, "", "", false);

    final List<TransitItinerary> all = getAllItineraries();
    final List<ItineraryItem> items = new ArrayList<>(all.size());
    for (TransitItinerary itinerary : all)
      items.add(mItems.itinerary(itinerary, mChoices));

    final TransitItinerary selected = getSelectedItinerary();
    final boolean detail = selected != null;
    ItineraryItem selectedItem = null;
    if (mSaved != null)
      selectedItem = mItems.itinerary(mSaved.getItinerary());
    else if (detail)
      selectedItem = items.get(mSelected);
    final ConnectionsState state = new ConnectionsState(
        detail ? ConnectionsState.Screen.DETAIL : ConnectionsState.Screen.LIST, timeLabel, mArriveBy, mLoading,
        mLoadingEarlier, mLoadingLater, mError, mPagingError, items,
        !mLoading && mError == null && mPreviousCursor != null, !mLoading && mError == null && mNextCursor != null,
        selectedItem, detail ? mItems.legs(selected, mExpandedLegs) : Collections.emptyList(), providerName(),
        attributionUrl(), viewMode, mSaved != null, detail && mSavedStore.contains(TransitItemFactory.key(selected)),
        mSaved != null && mSaved.isPast(now),
        detail ? mItems.getFormatter().formatDate(selected.getStartTime(), zoneOf(selected)) : null, now,
        label(mFromName), label(mToName), mSaved == null && TransitDateRange.isFarAhead(mTime, now));
    state.mAlternatives = mSaved == null ? alternatives(all, detail) : null;
    state.mCanChooseAlternatives = mSaved == null;
    if (mSaved == null && mUpdatedAt != null)
    {
      state.mUpdatedAt = mItems.getFormatter().formatDeviceTime(mUpdatedAt);
      state.mOutdated = mRefreshError != null || secondsSince(mUpdatedAt) >= OUTDATED_SECONDS;
      state.mRefreshError = mRefreshError;
      state.mRefreshing = mRefreshing;
    }
    return state;
  }

  /** The open ride's alternatives; in the detail view only those of the shown connection. */
  @Nullable
  private AlternativesItem alternatives(@NonNull List<TransitItinerary> all, boolean detail)
  {
    final LegChoices.Session session = mChoices.getSession();
    if (session == null)
      return null;
    for (int i = 0; i < all.size(); ++i)
    {
      final TransitItinerary original = all.get(i);
      if (!TransitItemFactory.key(original).equals(session.getKey()))
        continue;
      if (detail && i != mSelected)
        return null;
      return mItems.alternatives(session, i, mChoices.current(original), mChoices.openLegIndex(original),
                                 mChoices.selectedOption());
    }
    return null;
  }

  private void startQuery(boolean debounce)
  {
    // A date chosen days ago (the presenter lives as long as the app): search for now instead of the past.
    if (new TransitDateRange(mClock.now(), mItems.getFormatter().getDeviceZone()).isPastDay(mTime))
    {
      mTime = null;
      mArriveBy = false;
    }
    final int generation = ++mGeneration;
    final boolean hadSelection = mSelected >= 0 || mSaved != null;
    mSaved = null;
    resetResults();
    mLoading = true;
    mError = null;
    if (hadSelection)
      clearDisplay();
    render();
    if (debounce)
      mDebouncer.submit(() -> sendQuery(generation));
    else
    {
      mDebouncer.cancel();
      sendQuery(generation);
    }
  }

  private void sendQuery(int generation)
  {
    if (generation != mGeneration || mFrom == null || mTo == null)
      return;
    final TransitPlanRequest request =
        new TransitPlanRequest(mFrom, mTo, mTime, mArriveBy, null, mOptions.getOptions());
    mRequest = request;
    mRegistry.plan(request)
        .onSuccess(result -> onFirstPage(generation, result))
        .onFailure(error -> onFirstPageFailed(generation, error));
  }

  private void onFirstPage(int generation, @NonNull ProviderResult<TransitPlan> result)
  {
    if (generation != mGeneration)
      return;
    final TransitPlan plan = result.getValue();
    mLoading = false;
    mUpdatedAt = mClock.now();
    mProvider = result.getProvider();
    mItineraries.addAll(plan.getItineraries());
    mDirect.addAll(plan.getDirect());
    mPreviousCursor = plan.getPreviousPageCursor();
    mNextCursor = plan.getNextPageCursor();
    render();
    if (mListener != null)
      mListener.onQueryFinished(true);
    overlay(plan.getItineraries());
  }

  private void onFirstPageFailed(int generation, @NonNull Throwable error)
  {
    if (generation != mGeneration)
      return;
    mLoading = false;
    mError = TransitError.from(error);
    render();
    if (mListener != null)
      mListener.onQueryFinished(false);
  }

  private void resetResults()
  {
    for (DbOverlayService.Cancellable call : mOverlayCalls)
      call.cancel();
    mOverlayCalls.clear();
    mAwaitingDb.clear();
    mEarlierKeys.clear();
    mUpdatedAt = null;
    mRefreshTriedAt = null;
    mRefreshing = false;
    mRefreshError = null;
    mFailedRefreshes = 0;
    mChoices.reset();
    mItineraries.clear();
    mDirect.clear();
    mPreviousCursor = null;
    mNextCursor = null;
    mLoadingEarlier = false;
    mLoadingLater = false;
    mPagingError = null;
    mSelected = -1;
    mExpandedLegs.clear();
  }

  /** Asks the DB overlay for the trains of new connections; results of an outdated query are dropped. */
  private void overlay(@NonNull List<TransitItinerary> itineraries)
  {
    final DbOverlayService db = mDbOverlay.get();
    if (db == null || itineraries.isEmpty())
      return;
    final int generation = mGeneration;
    mOverlayCalls.add(db.itineraries(itineraries, (original, overlaid) -> {
      if (generation == mGeneration)
        replace(original, overlaid);
    }));
  }

  /**
   * Shows a connection with DB data instead of the found one. A connection the user is changing (open alternatives
   * or a chosen other departure) keeps its data, its alternatives belong to it.
   */
  private void replace(@NonNull TransitItinerary original, @NonNull TransitItinerary overlaid)
  {
    // After a refresh, the connection with the DB data of before is shown until now.
    final TransitItinerary shown = mAwaitingDb.remove(original);
    if (shown != null)
      original = shown;
    final int index = indexOf(mItineraries, original);
    if (index < 0)
      return;
    final String key = TransitItemFactory.key(original);
    final LegChoices.Session session = mChoices.getSession();
    if (mChoices.getChange(original) != null || (session != null && session.getKey().equals(key)))
      return;
    mItineraries.set(index, overlaid);
    if (shown != null && index == mSelected)
      mDisplayed = mChoices.current(overlaid);
    else if (index == mSelected && mSaved == null)
      display(mChoices.current(overlaid));
    render();
  }

  private static int indexOf(@NonNull List<TransitItinerary> list, @Nullable TransitItinerary itinerary)
  {
    for (int i = 0; i < list.size(); ++i)
      if (list.get(i) == itinerary)
        return i;
    return -1;
  }

  /** Transit connections in time order, followed by alternatives without transit (e.g. walking). */
  @NonNull
  private List<TransitItinerary> getAllItineraries()
  {
    if (mDirect.isEmpty())
      return mItineraries;
    final List<TransitItinerary> all = new ArrayList<>(mItineraries);
    all.addAll(mDirect);
    return all;
  }

  /** Itineraries of a further page that are not shown yet (pages may overlap). */
  @NonNull
  private List<TransitItinerary> newItineraries(@NonNull List<TransitItinerary> page)
  {
    final Set<String> known = new HashSet<>();
    for (TransitItinerary itinerary : mItineraries)
      known.add(TransitItemFactory.key(itinerary));
    final List<TransitItinerary> result = new ArrayList<>();
    for (TransitItinerary itinerary : page)
      if (known.add(TransitItemFactory.key(itinerary)))
        result.add(itinerary);
    return result;
  }

  @Nullable
  private static String zoneOf(@NonNull TransitItinerary itinerary)
  {
    return itinerary.getLegs().isEmpty() ? null : itinerary.getLegs().get(0).getFrom().getTimeZone();
  }

  @Nullable
  private static TransitPlace firstPlace(@NonNull TransitItinerary itinerary)
  {
    return itinerary.getLegs().isEmpty() ? null : itinerary.getLegs().get(0).getFrom();
  }

  @Nullable
  private static TransitPlace lastPlace(@NonNull TransitItinerary itinerary)
  {
    final List<TransitLeg> legs = itinerary.getLegs();
    return legs.isEmpty() ? null : legs.get(legs.size() - 1).getTo();
  }

  /** The query location if it has coordinates, otherwise the coordinates of the place in the result. */
  @Nullable
  private static TransitLocation coordinates(@Nullable TransitLocation query, @Nullable TransitPlace place)
  {
    if (query != null && !query.isStop())
      return query;
    if (place != null && isValidCoordinate(place.getLat(), place.getLon()))
      return TransitLocation.fromCoordinates(place.getLat(), place.getLon());
    return null;
  }

  private static boolean isValidCoordinate(double lat, double lon)
  {
    return !Double.isNaN(lat) && !Double.isNaN(lon) && Math.abs(lat) <= 90 && Math.abs(lon) <= 180;
  }

  /** The given name, or the first (last) stop with public transport, or "Start" ("Destination"). */
  @NonNull
  private String placeName(@NonNull String name, @NonNull TransitItinerary itinerary, boolean start)
  {
    if (!name.trim().isEmpty())
      return name.trim();
    final TransitLeg leg = start ? itinerary.getFirstTransitLeg() : itinerary.getLastTransitLeg();
    if (leg != null)
      return mItems.getFormatter().placeName(start ? leg.getFrom() : leg.getTo());
    return start ? mItems.getFormatter().getTexts().start() : mItems.getFormatter().getTexts().destination();
  }

  /** The name of a place for the view; an empty name stands for the own position. */
  @NonNull
  private String label(@NonNull String name)
  {
    return name.trim().isEmpty() ? mItems.getFormatter().getTexts().myPosition() : name.trim();
  }

  @Nullable
  private String providerId()
  {
    return mProvider != null ? mProvider.getId() : null;
  }

  @Nullable
  private TransitProvider currentProvider()
  {
    if (mProvider != null)
      return mProvider;
    for (TransitProvider provider : mRegistry.getProviders())
      if (provider instanceof TransitRoutingProvider && provider.isEnabled())
        return provider;
    return null;
  }

  @Nullable
  private String providerName()
  {
    final TransitProvider provider = currentProvider();
    return provider != null ? provider.getName() : null;
  }

  @Nullable
  private String attributionUrl()
  {
    final TransitProvider provider = currentProvider();
    return provider != null ? provider.getAttributionUrl() : null;
  }

  private void display(@NonNull TransitItinerary itinerary)
  {
    mDisplayed = itinerary;
    mRouteDisplay.show(itinerary);
  }

  private void clearDisplay()
  {
    mDisplayed = null;
    mRouteDisplay.clear();
  }

  /** A ride of a connection was changed or its alternatives changed. */
  private void onChoicesChanged()
  {
    final TransitItinerary selected = getSelectedItinerary();
    if (selected != null && selected != mDisplayed)
      display(selected);
    render();
  }

  private void render()
  {
    if (mView != null)
      mView.render(getState());
  }
}
