// SPDX-License-Identifier: GPL-3.0-or-later
// Prints the screen's accessibility tree once per line read from stdin.
//
// `uiautomator dump` starts a new virtual machine and connects to the
// accessibility service every time, which takes minutes on an emulator without
// hardware acceleration and then often times out.  This stays connected.
// native/test/android.py compiles it and runs it with app_process.

import android.app.UiAutomation;
import android.graphics.Rect;
import android.os.HandlerThread;
import android.os.Looper;
import android.view.accessibility.AccessibilityNodeInfo;

import java.io.BufferedReader;
import java.io.InputStreamReader;

public final class Dumper {
    public static void main(String[] args) throws Exception {
        // the accessibility client posts to it, and app_process has none
        Looper.prepareMainLooper();
        HandlerThread thread = new HandlerThread("dumper");
        thread.start();
        Class<?> connection = Class.forName("android.app.IUiAutomationConnection");
        Object shell = Class.forName("android.app.UiAutomationConnection").getDeclaredConstructor().newInstance();
        UiAutomation automation = UiAutomation.class.getDeclaredConstructor(Looper.class, connection)
                .newInstance(thread.getLooper(), shell);
        UiAutomation.class.getMethod("connectWithTimeout", int.class, long.class).invoke(automation, 0, 600000L);
        System.out.println("READY");

        BufferedReader input = new BufferedReader(new InputStreamReader(System.in));
        while (input.readLine() != null) {
            StringBuilder out = new StringBuilder("<hierarchy>");
            try {
                // without this Android 14 hands back stale nodes
                UiAutomation.class.getMethod("clearCache").invoke(automation);
                AccessibilityNodeInfo root = automation.getRootInActiveWindow();
                if (root != null) dump(root, out, 0);
            } catch (Exception e) {
                System.err.println(e);
            }
            System.out.println(out.append("</hierarchy>"));
            System.out.println("END");
            System.out.flush();
        }
        System.exit(0);
    }

    private static void dump(AccessibilityNodeInfo node, StringBuilder out, int depth) {
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        if (node.isVisibleToUser()) {
            out.append("<node");
            attribute(out, "text", node.getText());
            attribute(out, "content-desc", node.getContentDescription());
            attribute(out, "class", node.getClassName());
            attribute(out, "package", node.getPackageName());
            attribute(out, "enabled", String.valueOf(node.isEnabled()));
            attribute(out, "bounds", "[" + bounds.left + "," + bounds.top + "][" + bounds.right + "," + bounds.bottom + "]");
            out.append("/>");
        }
        for (int i = 0; depth < 100 && i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) dump(child, out, depth + 1);
        }
    }

    private static void attribute(StringBuilder out, String name, CharSequence value) {
        out.append(' ').append(name).append("=\"");
        for (int i = 0; value != null && i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '&') out.append("&amp;");
            else if (c == '<') out.append("&lt;");
            else if (c == '"') out.append("&quot;");
            else if (c == '\n') out.append("&#10;");
            else if (c >= 32 && c < 0xd800) out.append(c);
            else out.append(' ');
        }
        out.append('"');
    }
}
