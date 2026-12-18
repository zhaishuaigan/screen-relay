package com.phonescreen.mirror;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;

/**
 * 用无障碍服务的手势能力实现电脑鼠标对手机的点击、滑动与系统导航。
 * 键盘文本优先走 RemoteImeService；输入法不可用时，这里用 ACTION_SET_TEXT 兜底。
 */
public class RemoteControlService extends AccessibilityService {

    private static final String TAG = "PhoneScreenInput";
    private static volatile RemoteControlService instance;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    // AccessibilityNodeInfo 没有公开读取光标位置的 API，这里记录本程序最后一次设置的光标，
    // 未设置过时按"光标在文本末尾"处理，足以覆盖大多数远程输入场景。
    private static int lastSelectionStart = -1;
    private static int lastSelectionEnd = -1;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        Log.d(TAG, "accessibility service connected");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // 不需要监听事件，只在收到电脑指令时主动执行手势
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    public static boolean isConnected() {
        return instance != null;
    }

    private static void post(Runnable runnable) {
        MAIN.post(runnable);
    }

    private static GestureDescription gesture(Path path, long durationMs) {
        // 跟手滑动会传很短的时长（约 24ms），下限放宽到 16ms 避免被拉长成慢速滑动；
        // 单击/滚轮等传 80ms 以上不受影响。
        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(path, 0, Math.max(16, durationMs));
        return new GestureDescription.Builder().addStroke(stroke).build();
    }

    /** 屏幕像素坐标点击。 */
    public static void tap(final float x, final float y) {
        post(() -> {
            if (instance == null) return;
            Path path = new Path();
            path.moveTo(x, y);
            instance.dispatchGesture(gesture(path, 80), null, null);
        });
    }

    /** 屏幕像素坐标滑动，用于滚轮和普通滑动。 */
    public static void swipe(final float x1, final float y1, final float x2, final float y2,
                             final long durationMs) {
        post(() -> {
            if (instance == null) return;
            Path path = new Path();
            path.moveTo(x1, y1);
            path.lineTo(x2, y2);
            instance.dispatchGesture(gesture(path, durationMs), null, null);
        });
    }

    /**
     * 跟手滑动：一段很短的移动紧接一段在终点的停留。
     * 抬手时手指速度为 0，列表/内容只随鼠标位移走，松手不会惯性甩动；
     * 水平位移即左右滑动，垂直位移即上下滑动，方向由电脑端的增量坐标决定。
     */
    public static void followSwipe(final float x1, final float y1,
                                   final float x2, final float y2) {
        post(() -> {
            if (instance == null) return;
            long moveMs = 24;
            long holdMs = 10;
            Path move = new Path();
            move.moveTo(x1, y1);
            move.lineTo(x2, y2);
            GestureDescription.StrokeDescription first =
                    new GestureDescription.StrokeDescription(move, 0, moveMs, true);
            Path hold = new Path();
            hold.moveTo(x2, y2);
            GestureDescription.StrokeDescription second =
                    first.continueStroke(hold, moveMs, holdMs, false);
            GestureDescription desc = new GestureDescription.Builder()
                    .addStroke(first).addStroke(second).build();
            instance.dispatchGesture(desc, null, null);
        });
    }

    /** 输入法未启用时，直接改写当前输入框文本。 */
    public static void inputText(final String text) {
        if (TextUtils.isEmpty(text)) return;
        post(() -> {
            AccessibilityNodeInfo node = findEditableFocus();
            if (node == null) return;
            replaceText(node, text, false, false);
        });
    }

    /** 退格 / 删除。 */
    public static void key(final String key) {
        if (TextUtils.isEmpty(key)) return;
        post(() -> {
            if (instance == null) return;
            if ("Backspace".equals(key)) {
                deleteText(true, false);
            } else if ("Delete".equals(key)) {
                deleteText(false, true);
            } else if ("Enter".equals(key)) {
                enter();
            } else if ("Tab".equals(key)) {
                moveFocus(true);
            } else if ("ArrowLeft".equals(key) || "ArrowRight".equals(key)
                    || "ArrowUp".equals(key) || "ArrowDown".equals(key)
                    || "Home".equals(key) || "End".equals(key)) {
                moveSelection(key);
            }
        });
    }

    /** 快捷键兜底：目前可可靠支持 Ctrl+A 全选。复制粘贴走输入法更可靠。 */
    public static void shortcut(final String value) {
        post(() -> {
            if (instance == null) return;
            if ("Ctrl+A".equalsIgnoreCase(value)) {
                selectAll();
            }
        });
    }

    /** 系统导航键与投屏窗口底部按钮共用。 */
    public static void global(final String action) {
        post(() -> {
            if (instance == null) return;
            switch (action == null ? "" : action) {
                case "back":
                    instance.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK);
                    break;
                case "home":
                    instance.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME);
                    break;
                case "recents":
                    instance.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS);
                    break;
                case "notifications":
                    instance.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS);
                    break;
                case "quickSettings":
                    instance.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS);
                    break;
                case "powerDialog":
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        instance.performGlobalAction(AccessibilityService.GLOBAL_ACTION_POWER_DIALOG);
                    }
                    break;
                default:
                    break;
            }
        });
    }

    // ---- 文本编辑辅助 ----

    private static void deleteText(boolean before, boolean after) {
        AccessibilityNodeInfo node = findEditableFocus();
        if (node == null) return;
        replaceText(node, "", before, after);
    }

    private static void enter() {
        AccessibilityNodeInfo node = findEditableFocus();
        if (node == null) return;
        // ACTION_IME_ENTER 不是所有输入框都支持，统一用 ACTION_CLICK 触发当前焦点控件的默认动作
        node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        node.recycle();
    }

    private static void selectAll() {
        AccessibilityNodeInfo node = findEditableFocus();
        if (node == null) return;
        CharSequence text = node.getText();
        int length = text == null ? 0 : text.length();
        setSelection(node, 0, length);
        node.recycle();
    }

    private static void moveSelection(String key) {
        AccessibilityNodeInfo node = findEditableFocus();
        if (node == null) return;
        int[] range = selectionRange(node);
        int length = textLength(node);
        int end = range[1];
        int cursor = end;
        switch (key) {
            case "ArrowLeft":
                cursor = Math.max(0, end - 1);
                break;
            case "ArrowRight":
                cursor = Math.min(length, end + 1);
                break;
            case "Home":
                cursor = 0;
                break;
            case "End":
                cursor = length;
                break;
            default:
                // 上下键在单行输入框里保持原位；多行文本交给输入法处理
                break;
        }
        setSelection(node, cursor, cursor);
        node.recycle();
    }

    private static int textLength(AccessibilityNodeInfo node) {
        CharSequence text = node.getText();
        return text == null ? 0 : text.length();
    }

    /** 返回可操作的选区；无法读取系统光标时按"末尾"处理。 */
    private static int[] selectionRange(AccessibilityNodeInfo node) {
        int length = textLength(node);
        int start = lastSelectionStart;
        int end = lastSelectionEnd;
        if (start < 0 || end < 0 || start > length || end > length) {
            start = end = length;
        }
        if (start > end) {
            int tmp = start;
            start = end;
            end = tmp;
        }
        return new int[]{start, end};
    }

    private static void moveFocus(boolean forward) {
        AccessibilityNodeInfo root = instance.getRootInActiveWindow();
        if (root == null) return;
        ArrayList<AccessibilityNodeInfo> focusables = new ArrayList<>();
        collectFocusable(root, focusables);
        if (focusables.isEmpty()) {
            root.recycle();
            return;
        }
        AccessibilityNodeInfo current = instance.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        int index = -1;
        for (int i = 0; i < focusables.size(); i++) {
            if (focusables.get(i).equals(current)) {
                index = i;
                break;
            }
        }
        if (current != null && index < 0) current.recycle();
        int next = index < 0 ? 0 : (index + (forward ? 1 : -1) + focusables.size()) % focusables.size();
        AccessibilityNodeInfo target = focusables.get(next);
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
        for (int i = 0; i < focusables.size(); i++) {
            if (i != next) focusables.get(i).recycle();
        }
        root.recycle();
    }

    private static void collectFocusable(AccessibilityNodeInfo node, ArrayList<AccessibilityNodeInfo> out) {
        if (node == null) return;
        if (node.isFocusable() && node.isEnabled()) out.add(node);
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) collectFocusable(child, out);
        }
    }

    private static void replaceText(AccessibilityNodeInfo node, String insertion,
                                    boolean deleteBefore, boolean deleteAfter) {
        if (node == null) return;
        CharSequence current = node.getText();
        String text = current == null ? "" : current.toString();
        int[] range = selectionRange(node);
        int start = range[0];
        int end = range[1];
        if (deleteBefore) start = Math.max(0, start - 1);
        if (deleteAfter) end = Math.min(text.length(), end + 1);

        String insert = insertion == null ? "" : insertion;
        StringBuilder builder = new StringBuilder(text);
        builder.replace(start, end, insert);

        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, builder.toString());
        boolean ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        int cursor = Math.min(builder.length(), start + insert.length());
        if (ok) setSelection(node, cursor, cursor);
        node.recycle();
    }

    private static void setSelection(AccessibilityNodeInfo node, int start, int end) {
        if (node == null) return;
        lastSelectionStart = Math.max(0, start);
        lastSelectionEnd = Math.max(lastSelectionStart, end);
        Bundle args = new Bundle();
        args.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start);
        args.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end);
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args);
    }

    private static AccessibilityNodeInfo findEditableFocus() {
        if (instance == null) return null;
        AccessibilityNodeInfo focused = instance.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (canEdit(focused)) return focused;
        if (focused != null) focused.recycle();

        AccessibilityNodeInfo root = instance.getRootInActiveWindow();
        if (root == null) return null;
        AccessibilityNodeInfo found = findEditable(root);
        if (found == null) root.recycle();
        return found;
    }

    private static AccessibilityNodeInfo findEditable(AccessibilityNodeInfo node) {
        if (node == null) return null;
        if (node.isFocused() && canEdit(node)) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            AccessibilityNodeInfo found = findEditable(child);
            if (found != null) return found;
        }
        return null;
    }

    private static boolean canEdit(AccessibilityNodeInfo node) {
        if (node == null) return false;
        int actions = node.getActions();
        return node.isEditable() || (actions & AccessibilityNodeInfo.ACTION_SET_TEXT) != 0;
    }
}
