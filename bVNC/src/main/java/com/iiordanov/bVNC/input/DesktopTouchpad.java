package com.iiordanov.bVNC.input;

import android.view.MotionEvent;
import android.view.ViewConfiguration;
import com.undatech.opaque.InputCarriable;
import com.undatech.opaque.Viewable;
import com.undatech.remoteClientUi.R;

public final class DesktopTouchpad extends TouchInputHandlerTouchpad {
    private final int touchSlop;
    private boolean movedDuringDrag;
    private boolean pendingTap, sentModifiedTap;
    private int tapModifiers;

    private void click(int modifiers) {
        var pointer = remoteInput.getPointer();
        touchInputDelegate.showActionBar();
        pointer.leftButtonDown(pointer.getX(), pointer.getY(), modifiers);
        pointer.releaseButton(pointer.getX(), pointer.getY(), modifiers);
        viewable.movePanToMakePointerVisible();
    }

    private void confirmPendingTap() {
        if (!pendingTap) return;
        pendingTap = false;
        click(tapModifiers);
    }

    @Override public boolean onSingleTapUp(MotionEvent event) {
        if (secondPointerWasDown || thirdPointerWasDown) return true;
        tapModifiers = event.getMetaState() | remoteInput.getKeyboard().getMetaState();
        pendingTap = true;
        // Modified clicks act immediately, including several Ctrl-clicks in quick succession.
        if (tapModifiers != 0) {
            confirmPendingTap();
            sentModifiedTap = true;
        }
        return true;
    }

    @Override public boolean onSingleTapConfirmed(MotionEvent event) {
        confirmPendingTap();
        return true;
    }

    public float scrollWheel(float pixels, boolean horizontal, int meta) {
        float step = Math.max(1f, baseSwipeDist * 2);
        int steps = (int)(pixels / step);
        var pointer = remoteInput.getPointer();
        for (int n = 0; n < Math.min(12, Math.abs(steps)); n++) {
            if (horizontal && steps > 0) pointer.scrollLeft(pointer.getX(), pointer.getY(), meta);
            else if (horizontal) pointer.scrollRight(pointer.getX(), pointer.getY(), meta);
            else if (steps > 0) pointer.scrollUp(pointer.getX(), pointer.getY(), meta);
            else pointer.scrollDown(pointer.getX(), pointer.getY(), meta);
        }
        return pixels - steps * step;
    }

    public DesktopTouchpad(TouchInputDelegate delegate, Viewable canvas, InputCarriable input,
                           boolean debugLogging, float scrollRate) {
        super(delegate, canvas, input, debugLogging, scrollRate);
        touchSlop = ViewConfiguration.get(canvas.getContext()).getScaledTouchSlop();
    }

    @Override public String getDescription() {
        return viewable.getResources().getString(R.string.fold_touchpad_gestures);
    }

    @Override public void onLongPress(MotionEvent event) {
        if (dragMode || secondPointerWasDown || thirdPointerWasDown) return;
        var pointer = remoteInput.getPointer();
        int x = pointer.getX(), y = pointer.getY();
        pointer.rightButtonDown(x, y, event.getMetaState());
        pointer.releaseButton(x, y, event.getMetaState());
        if (viewable instanceof android.view.View view
                && com.iiordanov.bVNC.DesktopControlProfile.rightClickHaptic(view.getContext())) {
            view.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK);
        }
    }

    @Override public boolean onDoubleTap(MotionEvent firstTap) {
        pendingTap = false;
        return true;
    }

    @Override public boolean onDoubleTapEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            dragX = event.getX();
            dragY = event.getY();
            immersiveSwipe = inSwiping = false;
            dragMode = true;
            movedDuringDrag = false;
            var pointer = remoteInput.getPointer();
            pointer.leftButtonDown(pointer.getX(), pointer.getY(), event.getMetaState());
        }
        return true;
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_CANCEL) pendingTap = false;
        if (!dragMode) {
            if (action == MotionEvent.ACTION_UP && inScrolling && !inSwiping && !inScaling
                    && !secondPointerWasDown && !immersiveSwipe) {
                while (!distXQueue.isEmpty() && !distYQueue.isEmpty())
                    moveBy(distXQueue.remove(), distYQueue.remove(), event.getMetaState());
                viewable.movePanToMakePointerVisible();
            }
            boolean result = super.onTouchEvent(event);
            // A distant second contact cancels Android's pending confirmation without
            // starting a double tap. Finish the previous click before the new swipe.
            if (action == MotionEvent.ACTION_DOWN) confirmPendingTap();
            if (sentModifiedTap) {
                sentModifiedTap = false;
                MotionEvent cancel = MotionEvent.obtain(event);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                gestureDetector.onTouchEvent(cancel);
                cancel.recycle();
            }
            return result;
        }
        if (action == MotionEvent.ACTION_MOVE && !movedDuringDrag) {
            if (Math.hypot(event.getX() - dragX, event.getY() - dragY) <= touchSlop) return true;
            movedDuringDrag = true;
        }
        if (action == MotionEvent.ACTION_POINTER_DOWN) {
            var pointer = remoteInput.getPointer();
            pointer.releaseButton(pointer.getX(), pointer.getY(), event.getMetaState());
        }
        boolean quickLift = action == MotionEvent.ACTION_UP && !movedDuringDrag
                && event.getEventTime() - event.getDownTime() < ViewConfiguration.getLongPressTimeout()
                && Math.hypot(event.getX() - dragX, event.getY() - dragY) <= touchSlop;
        boolean consumed = super.onTouchEvent(event);
        // The second touch already supplied one press and release. Complete a quick double-click.
        if (quickLift) {
            click(event.getMetaState());
            return true;
        }
        return consumed;
    }
}
