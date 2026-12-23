package app.organicmaps.transit.ui;

import android.annotation.SuppressLint;
import android.content.Context;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.RecyclerView;
import app.organicmaps.R;
import app.organicmaps.transit.AlternativesItem;
import app.organicmaps.transit.ChangeItem;
import app.organicmaps.transit.ConnectionsState;
import app.organicmaps.transit.ItineraryItem;
import app.organicmaps.transit.ItineraryTimeline;
import app.organicmaps.transit.LineBadge;
import app.organicmaps.transit.TransitConnectionsPresenter;
import app.organicmaps.util.ThemeUtils;
import app.organicmaps.util.UiUtils;
import com.google.android.material.button.MaterialButton;
import java.util.ArrayList;
import java.util.List;

/** Connection list with "earlier" and "later" rows. */
final class ConnectionsAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder>
{
  private static final int TYPE_EARLIER = 0;
  private static final int TYPE_ITEM = 1;
  private static final int TYPE_LATER = 2;

  @NonNull
  private final TransitConnectionsPresenter mPresenter;
  @NonNull
  private List<ItineraryItem> mItems = new ArrayList<>();
  private boolean mShowEarlier;
  private boolean mShowLater;
  private boolean mLoadingEarlier;
  private boolean mLoadingLater;
  @Nullable
  private AlternativesItem mAlternatives;
  private boolean mCanChoose;

  ConnectionsAdapter(@NonNull TransitConnectionsPresenter presenter)
  {
    mPresenter = presenter;
  }

  void setState(@NonNull ConnectionsState state)
  {
    final List<String> before = rowKeys();
    mItems = state.getItems();
    mShowEarlier = state.canLoadEarlier() || state.isLoadingEarlier();
    mShowLater = state.canLoadLater() || state.isLoadingLater();
    mLoadingEarlier = state.isLoadingEarlier();
    mLoadingLater = state.isLoadingLater();
    mAlternatives = state.getAlternatives();
    mCanChoose = state.canChooseAlternatives();
    final List<String> after = rowKeys();
    // Keeps the visible rows in place when departed connections go or new ones come; every row is bound again.
    DiffUtil
        .calculateDiff(new DiffUtil.Callback() {
          @Override
          public int getOldListSize()
          {
            return before.size();
          }

          @Override
          public int getNewListSize()
          {
            return after.size();
          }

          @Override
          public boolean areItemsTheSame(int oldPosition, int newPosition)
          {
            return before.get(oldPosition).equals(after.get(newPosition));
          }

          @Override
          public boolean areContentsTheSame(int oldPosition, int newPosition)
          {
            return false;
          }
        }, false)
        .dispatchUpdatesTo(this);
  }

  /** Identity of each row: the rides of a connection, or a paging button. */
  @NonNull
  private List<String> rowKeys()
  {
    final List<String> result = new ArrayList<>(getItemCount());
    if (mShowEarlier)
      result.add("earlier");
    for (ItineraryItem item : mItems)
      result.add(item.getRidesKey());
    if (mShowLater)
      result.add("later");
    return result;
  }

  @Override
  public int getItemCount()
  {
    return mItems.size() + (mShowEarlier ? 1 : 0) + (mShowLater ? 1 : 0);
  }

  @Override
  public int getItemViewType(int position)
  {
    if (mShowEarlier && position == 0)
      return TYPE_EARLIER;
    if (mShowLater && position == getItemCount() - 1)
      return TYPE_LATER;
    return TYPE_ITEM;
  }

  /** Position of the card with the other departures, -1 if none. */
  int alternativesPosition()
  {
    if (mAlternatives == null || mAlternatives.getConnection() >= mItems.size())
      return -1;
    return mAlternatives.getConnection() + (mShowEarlier ? 1 : 0);
  }

  private int itemIndex(int position)
  {
    return position - (mShowEarlier ? 1 : 0);
  }

  @NonNull
  @Override
  public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType)
  {
    final LayoutInflater inflater = LayoutInflater.from(parent.getContext());
    if (viewType == TYPE_ITEM)
      return new ItemHolder(inflater.inflate(R.layout.item_transit_connection, parent, false));
    return new PagingHolder(inflater.inflate(R.layout.item_transit_paging, parent, false));
  }

  @Override
  public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position)
  {
    final int type = getItemViewType(position);
    if (type == TYPE_ITEM)
    {
      final int index = itemIndex(position);
      final ItemHolder item = (ItemHolder) holder;
      item.bind(mItems.get(index));
      item.bindAlternatives(index, mItems.get(index),
                            mAlternatives != null && mAlternatives.getConnection() == index ? mAlternatives : null,
                            mCanChoose, mPresenter);
      holder.itemView.setOnClickListener(v -> mPresenter.select(index));
      return;
    }
    final PagingHolder paging = (PagingHolder) holder;
    final boolean earlier = type == TYPE_EARLIER;
    paging.mButton.setText(earlier ? R.string.transit_earlier : R.string.transit_later);
    final boolean loading = earlier ? mLoadingEarlier : mLoadingLater;
    paging.mButton.setVisibility(loading ? View.INVISIBLE : View.VISIBLE);
    UiUtils.showIf(loading, paging.mProgress);
    paging.mButton.setOnClickListener(v -> {
      if (earlier)
        mPresenter.loadEarlier();
      else
        mPresenter.loadLater();
    });
  }

  private static final class PagingHolder extends RecyclerView.ViewHolder
  {
    final MaterialButton mButton;
    final View mProgress;

    PagingHolder(@NonNull View view)
    {
      super(view);
      mButton = view.findViewById(R.id.paging_button);
      mProgress = view.findViewById(R.id.paging_progress);
    }
  }

  static final class ItemHolder extends RecyclerView.ViewHolder
  {
    private final TextView mDeparture;
    private final TextView mDepartureDelay;
    private final TextView mArrival;
    private final TextView mArrivalDelay;
    private final TextView mDuration;
    private final JourneyBarView mBar;
    private final TextView mFirstBadge;
    private final TextView mDetails;
    private final View mCancelled;
    private final MaterialButton mAlternativesButton;
    private final TextView mChanged;
    private final TextView mDbNote;
    private final View mAlternatives;
    private final TextView mAlternativesTitle;
    private final View mAlternativesScroll;
    private final LinearLayout mAlternativesChips;
    private final View mAlternativesProgress;
    private final TextView mAlternativesMessage;
    private final View mChange;
    private final TextView mChangeText;
    private final View mUndo;
    // Where the finger came down on the card, for a long press on the first ride.
    private float mDownX = Float.NaN;
    private float mDownY = Float.NaN;

    ItemHolder(@NonNull View view)
    {
      super(view);
      mDeparture = view.findViewById(R.id.departure);
      mDepartureDelay = view.findViewById(R.id.departure_delay);
      mArrival = view.findViewById(R.id.arrival);
      mArrivalDelay = view.findViewById(R.id.arrival_delay);
      mDuration = view.findViewById(R.id.duration);
      mBar = view.findViewById(R.id.bar);
      mFirstBadge = view.findViewById(R.id.first_badge);
      mDetails = view.findViewById(R.id.details);
      mCancelled = view.findViewById(R.id.cancelled);
      mAlternativesButton = view.findViewById(R.id.alternatives_button);
      mChanged = view.findViewById(R.id.changed);
      mDbNote = view.findViewById(R.id.db_note);
      mAlternatives = view.findViewById(R.id.alternatives);
      mAlternativesTitle = view.findViewById(R.id.alternatives_title);
      mAlternativesScroll = view.findViewById(R.id.alternatives_scroll);
      mAlternativesChips = view.findViewById(R.id.alternatives_chips);
      mAlternativesProgress = view.findViewById(R.id.alternatives_progress);
      mAlternativesMessage = view.findViewById(R.id.alternatives_message);
      mChange = view.findViewById(R.id.alternatives_change);
      mChangeText = view.findViewById(R.id.alternatives_change_text);
      mUndo = view.findViewById(R.id.alternatives_undo);
    }

    /**
     * The first ride's other departures: holding it in the bar (a long press, haptic) or a tap on "Departures" shows
     * them in the card. A tap anywhere else on the card, the bar included, opens the connection; so does a long press
     * beside the first ride, when the finger is lifted (the usual Android behavior without a long click).
     *
     * @param alternatives the open ride's departures if they belong to this card.
     */
    @SuppressLint("ClickableViewAccessibility") // The touch listener only records where the finger came down.
    void bindAlternatives(int index, @NonNull ItineraryItem item, @Nullable AlternativesItem alternatives,
                          boolean canChoose, @NonNull TransitConnectionsPresenter presenter)
    {
      final int firstRide = firstRide(item);
      final boolean possible = canChoose && firstRide >= 0;
      final boolean open = alternatives != null && alternatives.getLegIndex() == firstRide;
      UiUtils.showIf(possible, mAlternativesButton);
      mAlternativesButton.setIconResource(open ? R.drawable.ic_expand_less : R.drawable.ic_expand_more);
      mAlternativesButton.setOnClickListener(possible ? v -> presenter.toggleAlternatives(index, firstRide) : null);
      mBar.setRide(possible ? firstRide : -1, open);
      if (possible)
      {
        itemView.setOnTouchListener((v, event) -> {
          if (event.getActionMasked() == MotionEvent.ACTION_DOWN)
          {
            mDownX = event.getX();
            mDownY = event.getY();
          }
          else if (event.getActionMasked() == MotionEvent.ACTION_UP
                   || event.getActionMasked() == MotionEvent.ACTION_CANCEL)
          {
            // E.g. a long press of a key later is not on the ride.
            mDownX = Float.NaN;
            mDownY = Float.NaN;
          }
          return false;
        });
        // View.performLongClick gives the haptic long press when this returns true.
        itemView.setOnLongClickListener(v -> {
          if (!isOnBarRide(mDownX, mDownY))
            return false;
          presenter.toggleAlternatives(index, firstRide);
          return true;
        });
      }
      else
      {
        itemView.setOnTouchListener(null);
        itemView.setOnLongClickListener(null);
        itemView.setLongClickable(false);
      }
      // Screen readers: the card's long click shows or hides the departures (the touch point does not matter).
      ViewCompat.replaceAccessibilityAction(
          itemView, AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_LONG_CLICK,
          possible ? itemView.getContext().getString(open ? R.string.transit_alt_hide : R.string.transit_alt_show)
                   : null,
          possible ? (view, arguments) -> {
            presenter.toggleAlternatives(index, firstRide);
            return true;
          } : null);

      final ChangeItem change = item.getChange();
      final Context context = itemView.getContext();
      UiUtils.setTextAndHideIfEmpty(mChanged, change != null && !open ? AlternativesViews.changed(context, change) : null);

      UiUtils.showIf(open, mAlternatives);
      if (!open)
        return;
      mAlternativesTitle.setText(
          alternatives.getNextLine() != null && (change == null || !change.isReplanned())
              ? context.getString(R.string.transit_alt_list_title, alternatives.getNextLine())
              : context.getString(R.string.transit_alt_list_title_only));
      AlternativesViews.bindChips(mAlternativesChips, alternatives, R.layout.item_transit_alternative_pill, true,
                                  presenter);
      UiUtils.showIf(!alternatives.getChips().isEmpty(), mAlternativesScroll);
      UiUtils.showIf(alternatives.isLoading() || alternatives.isReplanning(), mAlternativesProgress);
      UiUtils.setTextAndHideIfEmpty(mAlternativesMessage, AlternativesViews.message(context, alternatives));
      UiUtils.showIf(change != null, mChange);
      if (change != null)
      {
        mChangeText.setText(change.isReplanned() ? AlternativesViews.banner(context, change)
                                                 : AlternativesViews.changed(context, change));
        mUndo.setOnClickListener(v -> presenter.undoChange(index));
      }
    }

    /** True if a point in the card's coordinates is on the first ride in the bar. */
    private boolean isOnBarRide(float x, float y)
    {
      float left = 0;
      float top = 0;
      for (View view = mBar; view != itemView; view = (View) view.getParent())
      {
        if (Float.isNaN(x) || !(view.getParent() instanceof View))
          return false;
        left += view.getLeft() - ((View) view.getParent()).getScrollX();
        top += view.getTop() - ((View) view.getParent()).getScrollY();
      }
      return mBar.isOnRide(x - left, y - top);
    }

    /** Leg index of the first ride, -1 without rides. */
    private static int firstRide(@NonNull ItineraryItem item)
    {
      for (ItineraryTimeline.Segment segment : item.getTimeline().getSegments())
        if (segment.getKind() == ItineraryTimeline.Kind.RIDE)
          return segment.getLegIndex();
      return -1;
    }

    void bind(@NonNull ItineraryItem item)
    {
      TransitViews.bindTimes(mDeparture, mDepartureDelay, mArrival, mArrivalDelay, item);
      mDuration.setText(item.isWalkOnly() ? item.getDuration() : item.getDuration() + " · " + item.getTransfers());
      mBar.setTimeline(item.getTimeline());

      // First vehicle with its stop and track below the bar.
      final List<LineBadge> badges = item.getBadges();
      if (item.isWalkOnly() || badges.isEmpty())
        UiUtils.hide(mFirstBadge);
      else
      {
        UiUtils.show(mFirstBadge);
        TransitViews.bindBadge(mFirstBadge, badges.get(0));
      }
      if (item.isWalkOnly())
        mDetails.setText(mDetails.getContext().getString(R.string.transit_walk, item.getDuration()));
      else
        UiUtils.setTextAndHideIfEmpty(mDetails, item.getBoarding());
      UiUtils.showIf(item.isCancelled(), mCancelled);
      UiUtils.setTextAndHideIfEmpty(mDbNote, item.getDbNote());
      mDbNote.setTextColor(item.isDbWarning()
                               ? TransitViews.lateColor(mDbNote.getContext())
                               : ThemeUtils.getColor(mDbNote.getContext(), android.R.attr.textColorSecondary));
    }
  }
}
