package app.organicmaps.widget.menu;

import android.view.View;
import androidx.annotation.NonNull;
import app.organicmaps.util.UiUtils;

public class MainMenu
{
  private final View mFrame;
  private final OnMenuSizeChangedListener mOnMenuSizeChangedListener;
  private int mMenuHeight;

  public MainMenu(View frame, OnMenuSizeChangedListener onMenuSizeChangedListener)
  {
    mFrame = frame;
    mOnMenuSizeChangedListener = onMenuSizeChangedListener;
    mFrame.addOnLayoutChangeListener(new MainMenu.FrameLayoutChangeListener());
    setState(State.MENU, false);
  }

  public void setState(State state, boolean isFullScreen)
  {
    show(state == State.ROUTE_PREPARE && !isFullScreen);
  }

  public void show(boolean show)
  {
    if (show && mFrame.isShown())
      return;

    UiUtils.showIf(show, mFrame);
    mOnMenuSizeChangedListener.OnMenuSizeChange(show);
  }

  public int getMenuHeight()
  {
    return UiUtils.isVisible(mFrame) ? mMenuHeight : 0;
  }

  /**
   * better-maps: Right edge of the menu if it takes only a part of the width, beside the map (connections in
   * landscape); 0 otherwise.
   */
  public int getSideWidth()
  {
    return isBeside(mFrame) ? mFrame.getRight() : 0;
  }

  /** better-maps: True if the shown {@code frame} takes only a part of the width of its parent. */
  public static boolean isBeside(@NonNull View frame)
  {
    return UiUtils.isVisible(frame) && frame.getWidth() > 0 && frame.getParent() instanceof View parent
 && frame.getWidth() < parent.getWidth() * 3 / 4;
  }

  public enum State
  {
    MENU,
    NAVIGATION,
    ROUTE_PREPARE
  }

  public interface OnMenuSizeChangedListener
  {
    void OnMenuSizeChange(boolean visible);
  }

  private class FrameLayoutChangeListener implements View.OnLayoutChangeListener
  {
    @Override
    public void onLayoutChange(View v, int left, int top, int right, int bottom, int oldLeft, int oldTop, int oldRight,
                               int oldBottom)
    {
      mMenuHeight = bottom - top;
      mOnMenuSizeChangedListener.OnMenuSizeChange(UiUtils.isVisible(mFrame));
    }
  }
}
