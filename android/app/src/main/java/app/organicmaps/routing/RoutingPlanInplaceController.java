package app.organicmaps.routing;

import android.animation.Animator;
import android.animation.ValueAnimator;
import android.content.Intent;
import android.os.Bundle;
import androidx.activity.result.ActivityResultLauncher;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.MwmActivity;
import app.organicmaps.R;
import app.organicmaps.util.UiUtils;

public class RoutingPlanInplaceController extends RoutingPlanController
{
  @NonNull
  private final RoutingPlanListener mRoutingPlanListener;

  @Nullable
  private Animator mAnimator;
  // Waits for the first layout of the frame.
  @Nullable
  private Runnable mPendingAnimation;

  public RoutingPlanInplaceController(@NonNull MwmActivity activity,
                                      ActivityResultLauncher<Intent> startDrivingOptionsForResult,
                                      @NonNull RoutingPlanListener routingPlanListener,
                                      @NonNull RoutingBottomMenuListener listener)
  {
    super(activity.findViewById(R.id.routing_plan_frame), activity, startDrivingOptionsForResult, routingPlanListener,
          listener);
    mRoutingPlanListener = routingPlanListener;
  }

  public void show(final boolean show)
  {
    if (mAnimator != null)
    {
      mAnimator.removeAllListeners();
      mAnimator.cancel();
    }
    if (mPendingAnimation != null)
      getFrame().removeCallbacks(mPendingAnimation);
    mPendingAnimation = null;
    if (show)
      UiUtils.show(getFrame());

    animateFrame(show);
  }

  public void onSaveState(@NonNull Bundle outState)
  {
    saveRoutingPanelState(outState);
  }

  public void restoreState(@NonNull Bundle state)
  {
    restoreRoutingPanelState(state);
  }

  private void animateFrame(final boolean show)
  {
    if (!checkFrameHeight())
    {
      mPendingAnimation = () -> animateFrame(show);
      getFrame().post(mPendingAnimation);
      return;
    }
    mPendingAnimation = null;

    mRoutingPlanListener.onRoutingPlanStartAnimate(show);

    ValueAnimator animator =
        ValueAnimator.ofFloat(show ? -getFrame().getHeight() : 0, show ? 0 : -getFrame().getHeight());
    animator.addUpdateListener(animation -> getFrame().setTranslationY((Float) animation.getAnimatedValue()));
    animator.addListener(new UiUtils.SimpleAnimatorListener() {
      @Override
      public void onAnimationEnd(Animator animation)
      {
        if (!show)
          UiUtils.hide(getFrame());
        // The map is a SurfaceView: the system does not draw the window where it was transparent at the last layout.
        // A layout while the frame was still (partly) outside of the screen left a "hole" over the map, and the frame
        // stayed invisible in its final place. Lay out again to update the transparent region.
        getFrame().requestLayout();
      }
    });
    animator.setDuration(mAnimToggle);
    mAnimator = animator;
    animator.start();
  }

  public interface RoutingPlanListener
  {
    void onRoutingPlanStartAnimate(boolean show);
  }
}
