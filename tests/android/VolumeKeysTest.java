// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** One bracketed group is one panel outbox entry. */
public final class VolumeKeysTest extends VolumeKeys {
    private boolean waiting;
    private String events = "";
    private boolean screenReader;

    @Override boolean quickHold() { return screenReader; }
    @Override void quick() { events += "Q"; }

    @Override void delay(boolean start) {
        if (waiting == start) throw new AssertionError("unexpected timer change");
        waiting = start;
    }

    @Override void key(int usage, boolean down) {
        if (usage != POWER && usage != VOLUME_UP && usage != VOLUME_DOWN) throw new AssertionError(usage);
        events += (down ? "+" : "-") + (usage == POWER ? "P" : usage == VOLUME_UP ? "U" : "D");
    }

    @Override void chord(int... changes) {
        events += "[";
        for (int k : changes) key(Math.abs(k), k > 0);
        events += "]";
    }

    private void press(boolean up) { handle(up, true, false, true); }
    private void lift(boolean up) { handle(up, false, false, true); }
    private void timeout() {
        if (!waiting) throw new AssertionError("no timer");
        waiting = false;
        run();
    }

    private void expect(String expected) {
        if (waiting || !events.equals(expected)) throw new AssertionError("expected " + expected
                + ", got " + events + " waiting=" + waiting);
        events = "";
    }

    /** The screenshot's tap: its timer runs. */
    private void expectTap(String expected) {
        if (!waiting || !events.equals(expected)) throw new AssertionError("expected " + expected
                + " with the timer, got " + events + " waiting=" + waiting);
        events = "";
    }

    private void test() {
        for (boolean first : new boolean[]{true, false}) {
            for (boolean lifted : new boolean[]{true, false}) {
                press(first);
                press(first);  // duplicate
                press(!first);
                expectTap("[+P+U]");
                lift(lifted);
                expect("[-U-P]");
                press(lifted);  // still holding the other button
                lift(!lifted);
                lift(lifted);
                expect("");
            }
            press(first);
            lift(first);
            expect(first ? "[+U-U]" : "[+D-D]");
            for (boolean lifted : new boolean[]{true, false}) {
                press(first);
                timeout();
                expect(first ? "+U" : "+D");
                press(!first);
                expectTap(first ? "+P" : "[-D+U+P]");
                lift(lifted);
                expect("[-U-P]");
                lift(!lifted);
                expect("");
            }
            // Held past the tap (Android's accessibility shortcut): let go in iOS at once.
            press(first);
            press(!first);
            expectTap("[+P+U]");
            timeout();
            expect("[-U-P]");
            lift(first);
            lift(!first);
            expect("");
            press(first);
            timeout();
            press(!first);
            cancel();
            expect(first ? "+U+P[-U-P]" : "+D[-D+U+P][-U-P]");
        }

        press(true);
        handle(true, false, true, true);  // canceled before the timeout
        expect("");
        press(false);
        cancel();  // lost focus before the timeout
        run();
        lift(false);
        expect("");
        press(false);
        timeout();
        cancel();
        lift(false);
        expect("+D-D");
        handle(true, true, false, false);  // no delay on a Mac
        expect("+U");
        lift(true);
        expect("-U");

        // A screen reader: volume down held opens the quick actions, a short press is a press.
        screenReader = true;
        press(false);
        if (delayMs() != QUICK_HOLD_MS) throw new AssertionError("hold " + delayMs());
        timeout();
        expect("Q");
        lift(false);
        expect("");
        press(false);
        lift(false);
        expect("[+D-D]");
        press(false);
        press(true);  // a screenshot before the hold
        expectTap("[+P+U]");
        lift(true);
        lift(false);
        expect("[-U-P]");
        press(true);  // volume up as before
        timeout();
        expect("+U");
        lift(true);
        expect("-U");
        press(false);
        cancel();
        expect("");
    }

    public static void main(String[] args) { new VolumeKeysTest().test(); }
}
