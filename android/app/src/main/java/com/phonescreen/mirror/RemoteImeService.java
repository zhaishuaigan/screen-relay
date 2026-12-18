package com.phonescreen.mirror;

import android.inputmethodservice.InputMethodService;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.KeyEvent;
import android.view.inputmethod.InputConnection;

/**
 * 远程输入法：把电脑键盘事件直接提交给当前输入框。
 * 需要在手机系统「输入法管理」里启用并切换为本输入法；未启用时由无障碍服务兜底。
 */
public class RemoteImeService extends InputMethodService {

    private static final String TAG = "PhoneScreenIme";
    private static volatile RemoteImeService instance;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        Log.d(TAG, "remote ime created");
    }

    @Override
    public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    public static boolean isActive() {
        return instance != null;
    }

    public static boolean commitText(final String text) {
        if (instance == null || text == null) return false;
        MAIN.post(() -> {
            InputConnection connection = instance.getCurrentInputConnection();
            if (connection != null) connection.commitText(text, 1);
        });
        return true;
    }

    /** 发送单个按键或 Ctrl 组合键；返回 false 表示当前输入法不可用。 */
    public static boolean sendKey(final String key) {
        if (instance == null || key == null) return false;
        MAIN.post(() -> {
            InputConnection connection = instance.getCurrentInputConnection();
            if (connection == null) return;

            int meta = 0;
            String value = key;
            if (value.startsWith("Ctrl+")) {
                meta = KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON;
                value = value.substring(5);
            }
            int code = keyCode(value);
            if (code < 0) return;

            long now = System.currentTimeMillis();
            connection.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta));
            connection.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0, meta));
        });
        return true;
    }

    private static int keyCode(String value) {
        switch (value) {
            case "Backspace":
                return KeyEvent.KEYCODE_DEL;
            case "Delete":
                return KeyEvent.KEYCODE_FORWARD_DEL;
            case "Enter":
                return KeyEvent.KEYCODE_ENTER;
            case "Tab":
                return KeyEvent.KEYCODE_TAB;
            case "Space":
                return KeyEvent.KEYCODE_SPACE;
            case "ArrowUp":
                return KeyEvent.KEYCODE_DPAD_UP;
            case "ArrowDown":
                return KeyEvent.KEYCODE_DPAD_DOWN;
            case "ArrowLeft":
                return KeyEvent.KEYCODE_DPAD_LEFT;
            case "ArrowRight":
                return KeyEvent.KEYCODE_DPAD_RIGHT;
            case "Home":
                return KeyEvent.KEYCODE_MOVE_HOME;
            case "End":
                return KeyEvent.KEYCODE_MOVE_END;
            case "PageUp":
                return KeyEvent.KEYCODE_PAGE_UP;
            case "PageDown":
                return KeyEvent.KEYCODE_PAGE_DOWN;
            default:
                break;
        }
        if (value != null && value.length() == 1) {
            char c = Character.toUpperCase(value.charAt(0));
            if (c >= 'A' && c <= 'Z') return KeyEvent.KEYCODE_A + (c - 'A');
            if (c >= '0' && c <= '9') return KeyEvent.KEYCODE_0 + (c - '0');
        }
        return -1;
    }
}
