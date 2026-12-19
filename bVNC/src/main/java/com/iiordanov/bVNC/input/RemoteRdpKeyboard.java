package com.iiordanov.bVNC.input;

import static com.undatech.opaque.util.GeneralUtils.debugLog;

import android.os.Handler;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;

import com.iiordanov.bVNC.App;
import com.undatech.opaque.InputCarriable;
import com.undatech.opaque.RdpCommunicator;
import com.undatech.opaque.Viewable;
import com.undatech.opaque.input.RdpKeyboardMapper;
import com.undatech.opaque.input.RemotePointer;

public class RemoteRdpKeyboard extends RemoteKeyboard {
    private final android.util.SparseIntArray heldKeyMeta = new android.util.SparseIntArray();

    public boolean toggleDesktopModifier(int code) {
        if (!rdpcomm.isInNormalProtocol()) return false;
        int mask = switch (code) {
            case KeyEvent.KEYCODE_CTRL_LEFT -> CTRL_MASK;
            case KeyEvent.KEYCODE_ALT_LEFT -> ALT_MASK;
            case KeyEvent.KEYCODE_SHIFT_LEFT -> SHIFT_MASK;
            case KeyEvent.KEYCODE_META_LEFT -> SUPER_MASK;
            default -> throw new IllegalArgumentException("Unknown desktop modifier: " + code);
        };
        onScreenMetaState ^= mask;
        rdpcomm.setDesktopModifiers(onScreenMetaState);
        return (onScreenMetaState & mask) != 0;
    }

    @Override public void clearMetaState() {
        super.clearMetaState();
        rdpcomm.setDesktopModifiers(0);
    }

    public void releasePressedKeys() {
        int[] codes = new int[heldKeyMeta.size()];
        for (int i = 0; i < codes.length; i++) codes[i] = heldKeyMeta.keyAt(i);
        for (int code : codes) keyEvent(code, new KeyEvent(KeyEvent.ACTION_UP, code));
        clearMetaState();
    }
    public void sendCommittedText(String text) {
        if (!rdpcomm.isInNormalProtocol()) return;
        boolean command = (onScreenMetaState & (CTRL_MASK | ALT_MASK | SUPER_MASK)) != 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n' || c == '\t') {
                int code = c == '\n' ? KeyEvent.KEYCODE_ENTER : KeyEvent.KEYCODE_TAB;
                keyEvent(code, new KeyEvent(KeyEvent.ACTION_DOWN, code));
                keyEvent(code, new KeyEvent(KeyEvent.ACTION_UP, code));
            } else if (command) {
                String ru = "йцукенгшщзхъфывапролджэячсмитьбюё";
                String en = "qwertyuiop[]asdfghjkl;'zxcvbnm,.`";
                int index = ru.indexOf(Character.toLowerCase(c));
                char mapped = index >= 0 ? en.charAt(index) : c;
                KeyEvent[] events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(new char[]{mapped});
                if (events != null) for (KeyEvent event : events) keyEvent(event.getKeyCode(), event);
            } else {
                int start = i;
                while (i + 1 < text.length() && text.charAt(i + 1) != '\n' && text.charAt(i + 1) != '\t') i++;
                rdpcomm.commitUnicode(text, start, i + 1);
            }
        }
    }
    private final static String TAG = "RemoteRdpKeyboard";
    protected RdpKeyboardMapper keyboardMapper;
    protected Viewable canvas;
    protected InputCarriable remoteInput;
    private RdpCommunicator rdpcomm;

    public RemoteRdpKeyboard(
            RdpCommunicator r, Viewable v, InputCarriable i, Handler h,
            boolean debugLog, boolean preferSendingUnicode
    ) {
        super(r, v.getContext(), h, debugLog);
        rdpcomm = r;
        canvas = v;
        remoteInput = i;
        keyboardMapper = new RdpKeyboardMapper(preferSendingUnicode, debugLog);
        keyboardMapper.init(context);
        keyboardMapper.reset((RdpKeyboardMapper.KeyProcessingListener) r);
    }

    public boolean processLocalKeyEvent(int keyCode, KeyEvent evt, int additionalMetaState) {
        debugLog(App.debugLog, TAG, "processLocalKeyEvent: " + evt.toString() + " " + keyCode);
        // Drop repeated modifiers
        if (shouldDropModifierKeys(evt))
            return true;
        boolean isRepeat = evt.getRepeatCount() > 0;
        rdpcomm.remoteKeyboardState.detectHardwareMetaState(evt);

        if (rdpcomm != null && rdpcomm.isInNormalProtocol()) {
            RemotePointer pointer = remoteInput.getPointer();
            boolean down = (evt.getAction() == KeyEvent.ACTION_DOWN) ||
                    (evt.getAction() == KeyEvent.ACTION_MULTIPLE);
            int metaState = additionalMetaState | convertEventMetaState(evt);

            if (keyCode == KeyEvent.KEYCODE_MENU)
                return true;                           // Ignore menu key

            if (pointer.hardwareButtonsAsMouseEvents(keyCode, evt, metaState | onScreenMetaState))
                return true;

            // Detect whether this event is coming from a default hardware keyboard.
            metaState = onScreenMetaState | metaState;

            // Update the meta-state with writeKeyEvent.
            if (down) {
                rdpcomm.writeKeyEvent(keyCode, metaState, down);
                evt = injectMetaState(evt, metaState);
                heldKeyMeta.put(keyCode, metaState);
            } else {
                int heldMeta = heldKeyMeta.get(keyCode, metaState);
                rdpcomm.writeKeyEvent(keyCode, heldMeta, down);
                evt = injectMetaState(evt, heldMeta);
                heldKeyMeta.delete(keyCode);
            }

            if (keyCode == 0 && evt.getCharacters() != null /*KEYCODE_UNKNOWN*/) {
                String s = evt.getCharacters();
                debugLog(App.debugLog, TAG, "processLocalKeyEvent: getCharacters: " + s);

                if (s != null) {
                    int numchars = s.length();
                    for (int i = 0; i < numchars; i++) {
                        KeyEvent event = new KeyEvent(evt.getEventTime(), s.substring(i, i + 1), KeyCharacterMap.FULL, 0);
                        keyboardMapper.processAndroidKeyEvent(event, isRepeat);
                    }
                }
                return true;
            } else {
                // Send the key to be processed through the KeyboardMapper.
                return keyboardMapper.processAndroidKeyEvent(evt, isRepeat);
            }
        } else {
            return false;
        }
    }

    public void sendMetaKey(MetaKeyBean meta) {
        RemotePointer pointer = remoteInput.getPointer();
        int x = pointer.getX();
        int y = pointer.getY();

        if (meta.isMouseClick()) {
            //Log.i("RemoteRdpKeyboard", "is a mouse click");
            int button = meta.getMouseButtons();
            switch (button) {
                case RemoteVncPointer.MOUSE_BUTTON_LEFT:
                    pointer.leftButtonDown(x, y, meta.getMetaFlags() | onScreenMetaState);
                    break;
                case RemoteVncPointer.MOUSE_BUTTON_RIGHT:
                    pointer.rightButtonDown(x, y, meta.getMetaFlags() | onScreenMetaState);
                    break;
                case RemoteVncPointer.MOUSE_BUTTON_MIDDLE:
                    pointer.middleButtonDown(x, y, meta.getMetaFlags() | onScreenMetaState);
                    break;
                case RemoteVncPointer.MOUSE_BUTTON_SCROLL_UP:
                    pointer.scrollUp(x, y, meta.getMetaFlags() | onScreenMetaState);
                    break;
                case RemoteVncPointer.MOUSE_BUTTON_SCROLL_DOWN:
                    pointer.scrollDown(x, y, meta.getMetaFlags() | onScreenMetaState);
                    break;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
            }
            pointer.releaseButton(x, y, meta.getMetaFlags() | onScreenMetaState);

            //rfb.writePointerEvent(x, y, meta.getMetaFlags()|onScreenMetaState, button);
            //rfb.writePointerEvent(x, y, meta.getMetaFlags()|onScreenMetaState, 0);
        } else if (meta.equals(MetaKeyBean.keyCtrlAltDel)) {
            // TODO: I should not need to treat this specially anymore.
            int savedMetaState = onScreenMetaState;
            // Update the metastate
            rfb.writeKeyEvent(0, RemoteKeyboard.CTRL_MASK | RemoteKeyboard.ALT_MASK, false);
            keyboardMapper.processAndroidKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, 112), false);
            keyboardMapper.processAndroidKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, 112), false);
            rfb.writeKeyEvent(0, savedMetaState, false);
        } else {
            sendKeySym(meta.getKeySym(), meta.getMetaFlags());
        }
    }
}
