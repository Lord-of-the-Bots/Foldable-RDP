package com.iiordanov.bVNC.input;

import android.content.Context;
import android.os.Handler;

import com.iiordanov.bVNC.Constants;
import com.iiordanov.bVNC.DesktopControlProfile;
import com.iiordanov.bVNC.Utils;
import com.undatech.opaque.InputCarriable;
import com.undatech.opaque.RfbConnectable;
import com.undatech.opaque.Viewable;

public class RemoteRdpPointer extends RemotePointer {

    private final static int POINTER_FLAGS_WHEEL = 0x0200; // 512
    private final static int POINTER_FLAGS_HWHEEL = 0x0400;
    private final static int POINTER_FLAGS_WHEEL_NEGATIVE = 0x0100; // 256
    /*
    private final static int MOUSE_BUTTON_NONE = 0x0000;
     */
    private final static int MOUSE_BUTTON_MOVE = 0x0800; // 2048
    private final static int MOUSE_BUTTON_LEFT = 0x1000; // 4096
    private final static int MOUSE_BUTTON_RIGHT = 0x2000; // 8192

    private static final int MOUSE_BUTTON_MIDDLE = 0x4000; // 16384
    private static final int MOUSE_BUTTON_SCROLL_UP = POINTER_FLAGS_WHEEL | 0x0078;
    private static final int MOUSE_BUTTON_SCROLL_DOWN = POINTER_FLAGS_WHEEL | POINTER_FLAGS_WHEEL_NEGATIVE | 0x0088;

    public RemoteRdpPointer(
            RfbConnectable rfbConnectable, Context context, InputCarriable remoteInput,
            Viewable canvas, Handler handler, boolean useDpadAsPointer, boolean debugLogging
    ) {
        super(rfbConnectable, context, remoteInput, canvas, handler, useDpadAsPointer, debugLogging);
        setSensitivity(DesktopControlProfile.initialCursorSensitivity(context,
                canvas instanceof android.view.View view ? view : null));
    }

    public static int savedSpeedStep(Context context) {
        int slider = Utils.querySharedPreferencesInt(context, Constants.touchpadSensitivity,
                Utils.isFoldable(context) ? 8 : Constants.DEFAULT_TOUCHPAD_SENSITIVITY);
        return Math.max(0, Math.min(11, slider));
    }

    public static float savedSensitivity(Context context) {
        return (savedSpeedStep(context) + 1) * .4f;
    }

    @Override
    public void setRelativeEvents(boolean relative) {
        relativeEvents = relative;
        setAccelerated(!relative && DEFAULT_ACCELERATED);
    }

    @Override public boolean hardwareButtonsAsMouseEvents(int code, android.view.KeyEvent event, int meta) {
        if (code == android.view.KeyEvent.KEYCODE_VOLUME_UP || code == android.view.KeyEvent.KEYCODE_VOLUME_DOWN)
            return false;
        if (code == android.view.KeyEvent.KEYCODE_BACK || code == android.view.KeyEvent.KEYCODE_CAMERA) {
            if (code == android.view.KeyEvent.KEYCODE_BACK && !event.isFromSource(android.view.InputDevice.SOURCE_MOUSE))
                return false;
            if (event.getAction() == android.view.KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0)
                rightButtonDown(getX(), getY(), meta);
            else if (event.getAction() == android.view.KeyEvent.ACTION_UP)
                releaseButton(getX(), getY(), meta);
            return true;
        }
        return super.hardwareButtonsAsMouseEvents(code, event, meta);
    }

    private void sendButtonDownOrMoveButtonDown(int x, int y, int metaState) {
        if (prevPointerMask == pointerMask) {
            moveMouseButtonDown(x, y, metaState);
        } else {
            sendPointerEvent(x, y, metaState, false);
        }
    }

    @Override
    public void leftButtonDown(int x, int y, int metaState) {
        pointerMask = MOUSE_BUTTON_LEFT | POINTER_DOWN_MASK;
        sendButtonDownOrMoveButtonDown(x, y, metaState);
    }

    @Override
    public void middleButtonDown(int x, int y, int metaState) {
        pointerMask = MOUSE_BUTTON_MIDDLE | POINTER_DOWN_MASK;
        sendButtonDownOrMoveButtonDown(x, y, metaState);
    }

    @Override
    public void rightButtonDown(int x, int y, int metaState) {
        pointerMask = MOUSE_BUTTON_RIGHT | POINTER_DOWN_MASK;
        sendButtonDownOrMoveButtonDown(x, y, metaState);
    }

    @Override
    public void scrollUp(int x, int y, int metaState) {
        protocomm.writePointerEvent(x, y, metaState | remoteInput.getKeyboard().getMetaState(), MOUSE_BUTTON_SCROLL_UP, false);
    }

    @Override
    public void scrollDown(int x, int y, int metaState) {
        protocomm.writePointerEvent(x, y, metaState | remoteInput.getKeyboard().getMetaState(), MOUSE_BUTTON_SCROLL_DOWN, false);
    }

    @Override
    public void scrollLeft(int x, int y, int metaState) {
        protocomm.writePointerEvent(x, y, metaState | remoteInput.getKeyboard().getMetaState(),
                POINTER_FLAGS_HWHEEL | POINTER_FLAGS_WHEEL_NEGATIVE | 0x0088, false);
    }

    @Override
    public void scrollRight(int x, int y, int metaState) {
        protocomm.writePointerEvent(x, y, metaState | remoteInput.getKeyboard().getMetaState(),
                POINTER_FLAGS_HWHEEL | 0x0078, false);
    }

    @Override
    public void moveMouse(int x, int y, int metaState) {
        pointerMask = MOUSE_BUTTON_MOVE | prevPointerMask;
        sendPointerEvent(x, y, metaState, true);
    }

    @Override
    public void moveMouseButtonDown(int x, int y, int metaState) {
        pointerMask = MOUSE_BUTTON_MOVE | POINTER_DOWN_MASK;
        sendPointerEvent(x, y, metaState, true);
    }

    @Override
    public void moveMouseButtonUp(int x, int y, int metaState) {
        pointerMask = MOUSE_BUTTON_MOVE;
        sendPointerEvent(x, y, metaState, true);
    }

    @Override
    public void releaseButton(int x, int y, int metaState) {
        pointerMask = MOUSE_BUTTON_MOVE;
        sendPointerEvent(x, y, metaState, false);
    }

    /**
     * Sends a pointer event to the server.
     */
    private void sendPointerEvent(int x, int y, int metaState, boolean isMoving) {

        int combinedMetaState = metaState | remoteInput.getKeyboard().getMetaState();

        if (canvas != null) {
            canvas.invalidateMousePosition();
            setNewPointerPosition(x, y);
            protocomm.writePointerEvent(pointerX, pointerY, combinedMetaState, MOUSE_BUTTON_MOVE, false);
            if (!isMoving) {
                if (prevPointerMask != 0)
                    protocomm.writePointerEvent(pointerX, pointerY, combinedMetaState, prevPointerMask & ~POINTER_DOWN_MASK, false);
                prevPointerMask = pointerMask == MOUSE_BUTTON_MOVE ? 0 : pointerMask;
                if (prevPointerMask != 0)
                    protocomm.writePointerEvent(pointerX, pointerY, combinedMetaState, prevPointerMask, false);
            }
            canvas.invalidateMousePosition();
        }
    }
}
