package com.phonescreen.mirror;

import android.text.TextUtils;
import android.util.Log;

import org.json.JSONObject;

/** 把电脑端发来的 JSON 控制指令转换为安卓端的点击、滑动、文本和按键。 */
final class RemoteInputController {

    private static final String TAG = "PhoneScreenInput";
    private static volatile int screenWidth = 1;
    private static volatile int screenHeight = 1;

    private RemoteInputController() {
    }

    static void configure(int width, int height) {
        screenWidth = Math.max(1, width);
        screenHeight = Math.max(1, height);
    }

    static void handle(JSONObject message) {
        if (message == null) return;
        String action = message.optString("action", "");
        try {
            switch (action) {
                case "tap":
                    tap(message.optDouble("x", 0), message.optDouble("y", 0));
                    break;
                case "swipe":
                    swipe(
                            message.optDouble("x", 0), message.optDouble("y", 0),
                            message.optDouble("x2", 0), message.optDouble("y2", 0),
                            message.optLong("duration", 260),
                            message.optInt("follow", 0) == 1
                    );
                    break;
                case "text":
                    text(message.optString("value", ""));
                    break;
                case "key":
                    key(message.optString("value", ""));
                    break;
                case "global":
                    RemoteControlService.global(message.optString("value", ""));
                    break;
                default:
                    break;
            }
        } catch (Throwable t) {
            Log.w(TAG, "handle input failed", t);
        }
    }

    private static void tap(double nx, double ny) {
        RemoteControlService.tap(px(nx, screenWidth), px(ny, screenHeight));
    }

    private static void swipe(double nx1, double ny1, double nx2, double ny2, long duration,
                              boolean follow) {
        if (follow) {
            // 跟手拖动：短促移动 + 终点停留，内容随鼠标位移走、松手不甩动
            RemoteControlService.followSwipe(
                    px(nx1, screenWidth), px(ny1, screenHeight),
                    px(nx2, screenWidth), px(ny2, screenHeight)
            );
            return;
        }
        // 滚轮/普通滑动保持较长时长，保留应用原有的惯性滚动手感
        long safeDuration = Math.min(600, Math.max(80, duration));
        RemoteControlService.swipe(
                px(nx1, screenWidth), px(ny1, screenHeight),
                px(nx2, screenWidth), px(ny2, screenHeight),
                safeDuration
        );
    }

    private static void text(String value) {
        if (TextUtils.isEmpty(value)) return;
        // 远程输入法更接近真实键盘；没启用时用无障碍直接改写输入框。
        if (RemoteImeService.isActive()) {
            RemoteImeService.commitText(value);
        } else {
            RemoteControlService.inputText(value);
        }
    }

    private static void key(String value) {
        if (TextUtils.isEmpty(value)) return;
        if ("Escape".equals(value)) {
            RemoteControlService.global("back");
            return;
        }
        if (value.startsWith("Ctrl+")) {
            if (!RemoteImeService.sendKey(value)) {
                RemoteControlService.shortcut(value);
            }
            return;
        }
        if (RemoteImeService.isActive()) {
            RemoteImeService.sendKey(value);
        } else {
            RemoteControlService.key(value);
        }
    }

    private static float px(double normalized, int size) {
        double value = Math.min(1d, Math.max(0d, normalized));
        return (float) (value * size);
    }
}
