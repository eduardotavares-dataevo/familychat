package br.com.dataevo.familychat;

import android.content.Context;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

final class SwipeReplyRow extends FrameLayout {
    private static final int INDICATOR_IDLE = 0xff243840;
    private final View bubble;
    private final TextView indicator;
    private final GradientDrawable indicatorBg;
    private final Runnable onSwipeReply;
    private final int touchSlop;
    private final float triggerPx;
    private final float maxDragPx;
    private final Rect tmpRect = new Rect();
    private float startX;
    private float startY;
    private boolean dragging;
    private boolean aborted;
    private boolean triggered;

    SwipeReplyRow(Context context, View bubble, boolean own, Runnable onSwipeReply) {
        super(context);
        this.bubble = bubble;
        this.onSwipeReply = onSwipeReply;
        float density = context.getResources().getDisplayMetrics().density;
        this.touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        this.triggerPx = 64f * density;
        this.maxDragPx = 84f * density;
        setClipChildren(false);
        setClipToPadding(false);

        int indSize = (int) (36f * density + 0.5f);
        int indMargin = (int) (10f * density + 0.5f);
        int bubbleMargin = (int) (4f * density + 0.5f);

        indicator = new TextView(context);
        indicator.setText("↩");
        indicator.setTextSize(18);
        indicator.setTextColor(MainActivity.INK);
        indicator.setGravity(Gravity.CENTER);
        indicatorBg = new GradientDrawable();
        indicatorBg.setShape(GradientDrawable.OVAL);
        indicatorBg.setColor(INDICATOR_IDLE);
        indicator.setBackground(indicatorBg);
        indicator.setAlpha(0f);
        indicator.setScaleX(0.75f);
        indicator.setScaleY(0.75f);
        indicator.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LayoutParams indLp = new LayoutParams(indSize, indSize, Gravity.START | Gravity.CENTER_VERTICAL);
        indLp.leftMargin = indMargin;
        addView(indicator, indLp);

        LayoutParams bubbleLp = new LayoutParams(
                LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT,
                own ? Gravity.END : Gravity.START
        );
        bubbleLp.setMargins(bubbleMargin, bubbleMargin, bubbleMargin, bubbleMargin);
        addView(bubble, bubbleLp);
    }

    private boolean isTouchInExcludedDescendant(ViewGroup group, float x, float y) {
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child.getVisibility() != View.VISIBLE) continue;
            if (child instanceof SeekBar || child instanceof HorizontalScrollView) {
                tmpRect.set(0, 0, child.getWidth(), child.getHeight());
                offsetDescendantRectToMyCoords(child, tmpRect);
                if (tmpRect.contains((int) x, (int) y)) return true;
            }
            if (child instanceof ViewGroup) {
                if (isTouchInExcludedDescendant((ViewGroup) child, x, y)) return true;
            }
        }
        return false;
    }

    private void updateDrag(float rawDx) {
        float tx = ChatPresentation.swipeTranslation(rawDx, triggerPx, maxDragPx);
        bubble.animate().cancel();
        indicator.animate().cancel();
        bubble.setTranslationX(tx);
        float progress = Math.min(1f, tx / triggerPx);
        indicator.setAlpha(progress);
        float scale = 0.75f + 0.25f * progress;
        indicator.setScaleX(scale);
        indicator.setScaleY(scale);
        boolean nowTriggered = rawDx >= triggerPx;
        if (nowTriggered && !triggered) {
            triggered = true;
            indicatorBg.setColor(MainActivity.ACTION);
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
        } else if (!nowTriggered && triggered) {
            triggered = false;
            indicatorBg.setColor(INDICATOR_IDLE);
        }
    }

    private void settle(boolean fire) {
        dragging = false;
        triggered = false;
        indicatorBg.setColor(INDICATOR_IDLE);
        if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
        bubble.animate().translationX(0f).setDuration(150).start();
        indicator.animate().alpha(0f).scaleX(0.75f).scaleY(0.75f).setDuration(150).start();
        if (fire && onSwipeReply != null) onSwipeReply.run();
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                startX = ev.getX();
                startY = ev.getY();
                dragging = false;
                triggered = false;
                aborted = isTouchInExcludedDescendant(this, startX, startY);
                return false;
            case MotionEvent.ACTION_MOVE:
                if (aborted) return false;
                float dx = ev.getX() - startX;
                float dy = ev.getY() - startY;
                if (Math.abs(dy) > touchSlop && Math.abs(dy) >= Math.abs(dx)) {
                    aborted = true;
                    return false;
                }
                if (dx < -touchSlop) {
                    aborted = true;
                    return false;
                }
                if (ChatPresentation.shouldStartSwipeReply(dx, dy, touchSlop)) {
                    dragging = true;
                    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                    updateDrag(dx);
                    return true;
                }
                return false;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                dragging = false;
                aborted = false;
                triggered = false;
                return false;
            default:
                return false;
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_MOVE:
                if (!dragging) return false;
                updateDrag(ev.getX() - startX);
                return true;
            case MotionEvent.ACTION_UP:
                if (dragging) {
                    settle(triggered);
                    return true;
                }
                return false;
            case MotionEvent.ACTION_CANCEL:
                if (dragging) {
                    settle(false);
                    return true;
                }
                return false;
            default:
                return super.onTouchEvent(ev);
        }
    }
}
