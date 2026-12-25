// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote.engine;

import android.view.MotionEvent;

import java.util.Arrays;

/** Converts the controller's multi-pointer MotionEvents into one virtual device event per contact. */
final class VirtualTouchGesture {
    interface Sender {
        boolean send(int action, int slot, int x, int y, float pressure);
    }

    // VirtualTouchEvent accepts 16 slots, whereas MotionEvent IDs can reach 31. Map live contacts only.
    private final int[] ids = new int[VirtualDisplayController.MAX_POINTERS];
    private final int[] xs = new int[ids.length];
    private final int[] ys = new int[ids.length];
    private final Sender sender;
    private int count;

    VirtualTouchGesture(Sender sender) {
        this.sender = sender;
        clear();
    }

    static int toolType(int action) {
        // VirtualTouchEvent requires the hidden MotionEvent.TOOL_TYPE_PALM for cancellation.
        return action == MotionEvent.ACTION_CANCEL ? 5 : MotionEvent.TOOL_TYPE_FINGER;
    }

    boolean active() {
        return count != 0;
    }

    void clear() {
        Arrays.fill(ids, -1);
        count = 0;
    }

    boolean cancel() {
        boolean ok = true;
        for (int i = 0; i < ids.length; i++) {
            if (ids[i] >= 0) ok &= sender.send(MotionEvent.ACTION_CANCEL, i, xs[i], ys[i], 0f);
        }
        clear();
        return ok;
    }

    private int find(int id) {
        for (int i = 0; i < ids.length; i++) if (ids[i] == id) return i;
        return -1;
    }

    boolean send(int action, int index, int[] points, int[] x, int[] y) {
        if (action == MotionEvent.ACTION_CANCEL) return cancel();
        boolean down = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN;
        boolean move = action == MotionEvent.ACTION_MOVE;
        boolean secondary = action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_POINTER_UP;
        if (points.length != count + (down ? 1 : 0) || (!secondary && !move && points.length != 1)) {
            cancel();
            return false;
        }
        int first = secondary ? index : 0;
        int end = move ? points.length : first + 1;
        int deviceAction = down ? MotionEvent.ACTION_DOWN : move ? MotionEvent.ACTION_MOVE : MotionEvent.ACTION_UP;
        for (int i = first; i < end; i++) {
            int slot = find(points[i]);
            if (down && slot < 0) slot = find(-1);
            if (slot < 0 || (down && ids[slot] >= 0)
                    || !sender.send(deviceAction, slot, x[i], y[i], down || move ? 0.72f : 0f)) {
                cancel();
                return false;
            }
            xs[slot] = x[i];
            ys[slot] = y[i];
            if (!move) {
                ids[slot] = down ? points[i] : -1;
                count += down ? 1 : -1;
            }
        }
        return true;
    }
}
