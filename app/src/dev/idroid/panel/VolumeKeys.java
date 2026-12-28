// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/**
 * Android keeps the power key. Both volume buttons together take an iOS screenshot: the side
 * button and volume up are pressed for CHORD_MS, then let go, never held, so that both keys
 * held for Android's accessibility shortcut do not reach iOS's power-off and Emergency SOS
 * slider. While quickHold() says so (a screen reader is on), volume down held for QUICK_HOLD_MS
 * opens the quick actions and does not reach iOS; a shorter press reaches iOS when it is let go.
 */
abstract class VolumeKeys implements Runnable {
    static final int CHORD_MS = 150;
    static final int QUICK_HOLD_MS = 600;
    // HID Usage Tables, Consumer page.
    static final int POWER = 0x30, VOLUME_UP = 0xE9, VOLUME_DOWN = 0xEA;

    abstract void delay(boolean start);
    abstract void key(int usage, boolean down);
    // One outbox entry. Negative usages release the key.
    abstract void chord(int... changes);
    /** Whether volume down held opens the quick actions. */
    boolean quickHold() { return false; }
    /** Volume down was held for QUICK_HOLD_MS. */
    void quick() { }

    /** How long the timer delay(true) starts runs. */
    long delayMs() { return state == State.QUICK ? QUICK_HOLD_MS : CHORD_MS; }

    private enum State { IDLE, PENDING, QUICK, VOLUME, SCREENSHOT, DRAIN }
    private State state = State.IDLE;
    private boolean upHeld, downHeld;

    void handle(boolean up, boolean down, boolean canceled, boolean defer) {
        if ((up ? upHeld : downHeld) == down) return;
        if (up) upHeld = down; else downHeld = down;
        if (state == State.DRAIN) {
            if (!upHeld && !downHeld) state = State.IDLE;
            return;
        }
        if (state == State.PENDING || state == State.QUICK || state == State.SCREENSHOT) delay(false);
        if (!down) {
            if ((state == State.PENDING || state == State.QUICK) && !canceled) {
                int usage = up ? VOLUME_UP : VOLUME_DOWN;
                chord(usage, -usage);
            } else {
                release(up);
            }
            state = upHeld || downHeld ? State.DRAIN : State.IDLE;
        } else if (upHeld && downHeld) {
            // A late second button can arrive after volume has started. Never leave
            // volume down held with power: iOS would show its emergency slider.
            if (state == State.VOLUME && !up) {
                key(POWER, true);  // volume up is already down
            } else if (state == State.VOLUME) {
                // Switch to volume up before pressing power, as in the up-first case.
                // Keep the writer from draining the release on its own (#4656).
                chord(-VOLUME_DOWN, VOLUME_UP, POWER);
            } else {
                chord(POWER, VOLUME_UP);
            }
            state = State.SCREENSHOT;
            delay(true);
        } else {
            // A lone volume press would put the volume indicator in the screenshot (#2481).
            state = !up && quickHold() ? State.QUICK : State.PENDING;
            if (state == State.QUICK) {
                delay(true);
                return;
            }
            if (defer) delay(true); else run();
        }
    }

    @Override public void run() {
        if (state == State.SCREENSHOT) {
            chord(-VOLUME_UP, -POWER);
            state = State.DRAIN;
            return;
        }
        if (state == State.QUICK) {
            state = State.DRAIN;  // nothing reaches iOS until both keys are up
            quick();
            return;
        }
        if (state != State.PENDING) return;
        state = State.VOLUME;
        key(upHeld ? VOLUME_UP : VOLUME_DOWN, true);
    }

    private void release(boolean up) {
        if (state == State.SCREENSHOT) chord(-VOLUME_UP, -POWER);
        if (state == State.VOLUME) key(up ? VOLUME_UP : VOLUME_DOWN, false);
    }

    void cancel() {
        if (state == State.PENDING || state == State.QUICK || state == State.SCREENSHOT) delay(false);
        release(upHeld);
        upHeld = downHeld = false;
        state = State.IDLE;
    }
}
