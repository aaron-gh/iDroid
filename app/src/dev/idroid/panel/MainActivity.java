// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.res.Configuration;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.window.BackEvent;
import android.window.OnBackAnimationCallback;
import android.window.OnBackInvokedDispatcher;

/**
 * The iPhone (or the Apple Watch: Device) that runs on this device: boots it (Kernel) and shows its screen, on the whole
 * of this one's, with its sound. The Android volume keys are the phone's volume keys; there
 * is no side button (iOS is set not to lock: tools/fwprep/data.go).
 */
public final class MainActivity extends Activity {
    static final String ACTION_MAC_RESTARTED = "dev.idroid.panel.MAC_RESTARTED";
    /** Wait before re-hiding unexpectedly visible bars so transient swipe peeks are not fought. */
    private static final long IMMERSIVE_REHIDE_DELAY_MS = 2000;

    private PanelLink link;
    private final MicLink mic = new MicLink(this);
    private AudioLink sound;
    private CameraLink camera;
    private HapticLink haptics;         // iOS's haptics, for this device's motor
    private VolumeLink volume;          // iOS's volume, for the phone's media volume
    private android.media.AudioManager audio;
    private int maxVolume;
    /** The Android stream iOS's volume follows: media, or accessibility (ScreenReader.ACCESSIBILITY_AUDIO). */
    private int volumeStream = android.media.AudioManager.STREAM_MUSIC;
    private float guestVolume = -1;  // iOS's, the last said
    private volatile float sentVolume = -1;   // what the phone last told the guest
    private volatile long guestAt;   // when iOS's last came
    private PanelView panel;
    private GuestQuickActions quickActions;
    private DirectTouch directTouch;  // iPhone and iPad: touches to iOS while a screen reader is on
    private IosKeyboard keyboard;     // iPhone and iPad: hardware keyboard keys to iOS
    private HomeReady homeReady;
    private DisplayManager displayManager;
    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int displayId) { }
        @Override public void onDisplayRemoved(int displayId) { }
        @Override public void onDisplayChanged(int displayId) {
            if (panel == null || mac || watch) return;
            android.view.Display d = panel.getDisplay();
            if (d != null && d.getDisplayId() != displayId) return;
            panel.syncRotation();
        }
    };
    private Kernel.EndListener end;  // Kernel.onEnd while this activity is the one
    private boolean watch;
    private boolean mac;
    private android.widget.FrameLayout macRoot;
    private int lastDensityDpi;
    private MacControls macControls;
    private MacExternalDisplay macExternal;
    private final ReturnKey returnKey = new ReturnKey();
    private Thread bootWatch;  // the boot's end, if this app process started it (watchBoot)
    private int bootWatched = -1;  // the boot that watcher belongs to: a new boot gets its own

    /** The watch's case around its panel, with the Digital Crown and the side button (WatchCase). */
    private WatchCase watchCase;

    private android.view.View withWatchCase(PanelView panel) {
        android.widget.FrameLayout all = new android.widget.FrameLayout(this);
        all.addView(panel);
        all.addView(watchCase = new WatchCase(this, panel, () -> link));
        return all;
    }

    /** macOS desktop overlay around the panel: floating IME keyboard + Mac modifier bar. */
    private android.view.View withMacControls(PanelView panel) {
        android.widget.FrameLayout all = new android.widget.FrameLayout(this);
        macRoot = all;
        all.addView(panel);
        macControls = new MacControls(this, () -> link);
        macExternal = new MacExternalDisplay(this, panel,
                (available, active, label) -> {
                    if (macControls != null) macControls.setExternalDisplay(available, active, label);
                },
                event -> macControls != null && macControls.handleKeyEvent(event),
                this::scheduleKeyRelease);
        macControls.setOnExternalToggle(macExternal::toggle);
        all.addView(macControls);
        return all;
    }

    private void syncMacDisplay() {
        if (!mac) return;
        int displayId = MacExternalDisplay.activityDisplayId(this);
        MacExternalDisplay.setLaunchDisplayId(displayId);
        setRequestedOrientation(displayId == android.view.Display.DEFAULT_DISPLAY
                ? android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                : android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        if (macExternal != null) macExternal.onActivityDisplayChanged();
    }

    private void rebuildMacControls() {
        boolean wasOpen = macControls.isKeyboardOpen();
        if (wasOpen) macControls.setKeyboardOpen(false);
        macControls.releaseAllKeys();
        macRoot.removeView(macControls);
        macControls = new MacControls(this, () -> link);
        if (macExternal != null) macControls.setOnExternalToggle(macExternal::toggle);
        macRoot.addView(macControls);
        if (wasOpen) macControls.setKeyboardOpen(true);
        if (macExternal != null) macExternal.refreshState();
    }

    private final Runnable releaseKeysIfUnfocused = () -> {
        if (macControls == null) return;
        if (!hasWindowFocus() && (macExternal == null || !macExternal.hasWindowFocus())) {
            macControls.releaseAllKeys();
        }
    };

    private void scheduleKeyRelease() {
        View decor = getWindow().peekDecorView();
        if (decor != null) {
            decor.removeCallbacks(releaseKeysIfUnfocused);
            decor.post(releaseKeysIfUnfocused);
        } else {
            releaseKeysIfUnfocused.run();
        }
    }

    private final Runnable reapplyImmersive = () -> {
        if (!hasWindowFocus() || isFinishing() || isInMultiWindowMode()) return;
        if (Build.VERSION.SDK_INT >= 30 && !shouldRehideSystemBarsApi30()) return;
        applyImmersiveMode();
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (!Device.current(this).ios()) WifiLink.stop();
        if (Setup.needed(this)) {  // a device not set up yet: the guide first
            startActivity(new android.content.Intent(this, SetupActivity.class));
            finish();
            return;
        }
        displayManager = getSystemService(DisplayManager.class);
        BatteryLink.start(this);  // the phone's battery, for the iOS running here
        TorchLink.start(this);    // the phone's camera LED, for the iOS running here
        if (Device.current(this).ios()) WifiLink.start(this);
        // Power Off in iOS: the system is off, and so is this window (the next start boots it).
        // Restart: it boots again, and the activity is made again for the new system's links.
        end = restart -> {
            if (!restart) {
                runOnUiThread(this::finishAndRemoveTask);
                return;
            }
            if (mac) MacExternalDisplay.setLaunchDisplayId(MacExternalDisplay.activityDisplayId(this));
            android.content.Context app = getApplicationContext();
            Kernel.boot(app);
            runOnUiThread(() -> {
                if (!isFinishing() && !isDestroyed()) recreate();
            });
        };
        Kernel.onEnd = end;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // The whole screen, under the system bars and around a camera cutout, as the
        // phone's own panel goes around its.
        if (Build.VERSION.SDK_INT >= 28) configureDisplayCutout();
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);

        audio = getSystemService(android.media.AudioManager.class);
        maxVolume = Math.max(1, audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC));
        Device device = Device.current(this);
        watch = device == Device.WATCH;
        mac = device == Device.MAC;
        lastDensityDpi = getResources().getConfiguration().densityDpi;
        if (mac) {
            syncMacDisplay();
        } else {
            setRequestedOrientation(watch
                    ? android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    : android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_USER);
        }
        panel = new PanelView(this);
        link = new PanelLink(panel, this);
        panel.setLink(link);
        readerMode = device.ios() && ScreenReader.on(this);
        if (device.ios()) {
            directTouch = new DirectTouch(this, panel);
            panel.onAccessChange(this::onPanelChange);
            keyboard = new IosKeyboard(this, panel);
        }
        if (device.ios()) LocationLink.ask(this);  // where it is, for iOS's Location Services (asked once)
        if (device.ios()) homeReady = new HomeReady(this, panel, new GuestShare(this, device.home(this)));
        if (watch) setContentView(withWatchCase(panel));
        else if (mac) {
            setContentView(withMacControls(panel));
            macControls.reloadPrefs();
            macControls.updateHardwareKeyboard(getResources().getConfiguration());
        } else if (device == Device.PAD) setContentView(panel.withZoomButton());
        else {
            setContentView(Build.VERSION.SDK_INT >= 30 ? aboveNavigationBar(panel) : panel);
            if (hasPip(this)) panel.onLayout(this::updatePip);
        }
        if (Build.VERSION.SDK_INT >= 30) installImmersiveInsetsListener();
        applyImmersiveMode();
        if (Build.VERSION.SDK_INT >= 34) followBackGestures();
        else if (Build.VERSION.SDK_INT >= 33) takeBack();
        if (!watch) Installer.recover(this);
        if (savedInstanceState == null) Installer.handle(this, getIntent());  // IPA files (InstallActivity)
        if (device.ios()) {
            quickActions = new GuestQuickActions(this, panel);
            panel.setAccessibilityDelegate(new PanelActions(this, panel, quickActions));
        }
        if (savedInstanceState == null) handleQuickActions(getIntent());
        UpdateCheck.onLaunch(this);  // a newer release on GitHub: offered in a dialog
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        if (ACTION_MAC_RESTARTED.equals(intent.getAction())) {
            if (!isFinishing() && !isDestroyed()) recreate();
            return;
        }
        if (hasWindowFocus()) GuestClipboard.onPanelFocus(this);
        Installer.handle(this, intent);
        handleQuickActions(intent);
    }

    private void handleQuickActions(android.content.Intent intent) {
        if (quickActions == null || !GuestQuickActions.ACTION.equals(intent.getAction())) return;
        if (hasWindowFocus()) quickActions.show();
        else pendingQuickActions = true;
    }

    private boolean pendingQuickActions;

    /** A completed back with no left-edge gesture closes macOS IME, takes iOS Home, or leaves the app. */
    private void backWithoutGesture() {
        if (macControls != null && macControls.isKeyboardOpen()) {
            macControls.setKeyboardOpen(false);
            return;
        }
        if (mac || !panel.showsIos()) {
            moveTaskToBack(true);
        } else {
            panel.home();
        }
    }

    /**
     * A back before Android 14, which says nothing of its gesture: the panel saw where the touch
     * that became it came down (PanelView.takenEdge). From the right edge it is Home, as on
     * Android 14; from the left edge it is nothing on iOS, as before (the middle of that edge is
     * iOS's own, PanelView.updateGestureExclusion). With no such touch it is the button's, so
     * Home, where Android has a back button: where it navigates by gestures, or does not say how,
     * the gesture was one the panel did not see (begun over a system bar, say) and its edge is
     * not known, so nothing is done rather than a Home that a swipe from the left did not ask for.
     */
    private void backUnseen() {
        if (mac || !panel.showsIos()) {
            backWithoutGesture();
            return;
        }
        int edge = panel.takenEdge();
        if (edge == PanelView.EDGE_RIGHT || (edge == PanelView.EDGE_NONE && hasBackButton())) backWithoutGesture();
    }

    /**
     * Whether Android is known to have a back button. Before Android 10 it always has. From
     * then on the system's own setting says (config_navBarInteractionMode: 2 is gestures, no
     * button), read through this activity's resources: the navigation mode is an overlay of the
     * framework's, which Resources.getSystem() does not have applied. A system that does not
     * say is not known to have one.
     */
    private boolean hasBackButton() {
        if (Build.VERSION.SDK_INT < 29) return true;
        int id = getResources().getIdentifier("config_navBarInteractionMode", "integer", "android");
        return id != 0 && getResources().getInteger(id) != 2;
    }

    /**
     * Android's back gesture from the left edge is iOS's, as it happens: the system tells how
     * the finger moves from the moment it takes the gesture, and the panel's finger moves with
     * it (PanelView.backStart). One from the right edge (iOS has none there) and a back with
     * no gesture (the button: onBackInvoked alone, or from Android 16 a gesture of no edge) go
     * through backWithoutGesture: Home, or with no iOS on the panel, out of the app.
     */
    @android.annotation.TargetApi(34)
    private void followBackGestures() {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                new OnBackAnimationCallback() {
                    private boolean following;  // a gesture under way, which iOS takes
                    private boolean fromLeft;   // a gesture under way from the left edge, taken or not

                    @Override
                    public void onBackStarted(BackEvent e) {
                        // The left edge alone is iOS's; macOS uses Android back directly.
                        fromLeft = !mac && e.getSwipeEdge() == BackEvent.EDGE_LEFT;
                        following = fromLeft && panel.backStart(e.getTouchX(), e.getTouchY());
                    }

                    @Override
                    public void onBackProgressed(BackEvent e) {
                        if (following) panel.backMove(e.getTouchX(), e.getTouchY());
                    }

                    @Override
                    public void onBackCancelled() {
                        if (following) panel.backEnd(false);
                        following = fromLeft = false;
                    }

                    @Override
                    public void onBackInvoked() {
                        boolean wasFollowing = following, wasFromLeft = fromLeft;
                        following = fromLeft = false;
                        if (wasFollowing) panel.backEnd(true);
                        // One from the left that iOS did not take is no Home either.
                        else if (!wasFromLeft || !panel.showsIos()) backWithoutGesture();
                    }
                });
    }

    /** Android 13: back is a callback, with nothing of the gesture before its end. */
    @android.annotation.TargetApi(33)
    private void takeBack() {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                this::backUnseen);
    }

    // Send both HID events on release: no repeated submits on a long press, and
    // no stuck key if Android cancels the press or a dialog takes focus.
    static final class ReturnKey {
        private int pressed = KeyEvent.KEYCODE_UNKNOWN;

        void cancel() { pressed = KeyEvent.KEYCODE_UNKNOWN; }

        boolean handle(KeyEvent e, PanelLink link) {
            if (e.getAction() == KeyEvent.ACTION_DOWN) {
                if (e.getRepeatCount() == 0) pressed = e.getKeyCode();
                return true;
            }
            if (e.getAction() != KeyEvent.ACTION_UP || pressed != e.getKeyCode()) return false;
            cancel();
            if (!e.isCanceled()) link.tapReturn();
            return true;
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (mac && e.getKeyCode() == KeyEvent.KEYCODE_BACK
                && (e.isFromSource(InputDevice.SOURCE_MOUSE) || e.isFromSource(InputDevice.SOURCE_TOUCHPAD))) {
            return true;
        }
        // Before Android 13 back is a key (from 13 on, onCreate's callback has it), with nothing
        // of the gesture before its end.
        if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (e.getAction() == KeyEvent.ACTION_UP && !e.isCanceled()) backUnseen();
            return true;
        }
        if (macControls != null && macControls.handleKeyEvent(e)) return true;
        if (keyboard != null && hasWindowFocus() && keyboard.handle(e, link)) return true;
        int usage;
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                View focused = getCurrentFocus();
                if (watch || mac || panel == null || !hasWindowFocus() || !panel.showsIos()
                        || (focused != null && focused != panel)) {
                    returnKey.cancel();
                    return super.dispatchKeyEvent(e);
                }
                return returnKey.handle(e, link) || super.dispatchKeyEvent(e);
            case KeyEvent.KEYCODE_VOLUME_UP:
            case KeyEvent.KEYCODE_VOLUME_DOWN:
                if (watch) { usage = 0; break; }  // the Digital Crown, below
                if (e.getRepeatCount() == 0 && (e.getAction() == KeyEvent.ACTION_DOWN || e.getAction() == KeyEvent.ACTION_UP))
                    volumeKey(e.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP, e.getAction() == KeyEvent.ACTION_DOWN);
                return true;
            // A headset's or keyboard's media keys: the consumer page's, as an iPhone's accessories send them.
            case KeyEvent.KEYCODE_HEADSETHOOK:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE: usage = PanelLink.USAGE_PLAY_PAUSE; break;
            case KeyEvent.KEYCODE_MEDIA_PLAY: usage = PanelLink.USAGE_PLAY; break;
            case KeyEvent.KEYCODE_MEDIA_PAUSE: usage = PanelLink.USAGE_PAUSE; break;
            case KeyEvent.KEYCODE_MEDIA_NEXT: usage = PanelLink.USAGE_NEXT; break;
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS: usage = PanelLink.USAGE_PREVIOUS; break;
            case KeyEvent.KEYCODE_VOLUME_MUTE: usage = PanelLink.USAGE_MUTE; break;
            default: return super.dispatchKeyEvent(e);
        }
        // A watch has no volume keys: this device's turn its Digital Crown, one way each, and
        // go on turning it while held (the crown is pressed, and the side button, on the case).
        if (watch && usage == 0) {
            if (e.getAction() == KeyEvent.ACTION_DOWN && watchCase != null)
                watchCase.spin(e.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP, e.getRepeatCount());
            return true;
        }
        if (e.getRepeatCount() == 0 && (e.getAction() == KeyEvent.ACTION_DOWN || e.getAction() == KeyEvent.ACTION_UP))
            link.key(usage, e.getAction() == KeyEvent.ACTION_DOWN);
        return true;
    }

    /** Draws into the display cutout so the iOS status bar renders edge-to-edge. */
    @android.annotation.TargetApi(28)
    private void configureDisplayCutout() {
        WindowManager.LayoutParams attrs = getWindow().getAttributes();
        attrs.layoutInDisplayCutoutMode = Build.VERSION.SDK_INT >= 30
                ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        getWindow().setAttributes(attrs);
    }

    static final String NAV_BAR = "navigation-bar";

    /**
     * Whether Android's navigation bar stays shown (a phone's setting, off by default): with
     * every bar hidden, a swipe up from the bottom edge meant for iOS's home indicator can
     * reveal Android's bar instead (three-button navigation, or gestures on some devices).
     */
    private boolean keepsNavigationBar() {
        if (readerMode) return false;  // iOS takes the whole display while a screen reader is on
        return Build.VERSION.SDK_INT >= 30 && Device.current(this) == Device.PHONE
                && getSharedPreferences("panel", MODE_PRIVATE).getBoolean(NAV_BAR, false);
    }

    /** The panel in a container padded by the navigation bar while it is kept shown. */
    @android.annotation.TargetApi(30)
    private View aboveNavigationBar(PanelView panel) {
        android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        root.setBackgroundColor(0xff000000);
        root.addView(panel);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets nav = keepsNavigationBar()
                    ? insets.getInsets(WindowInsets.Type.navigationBars()) : android.graphics.Insets.NONE;
            v.setPadding(nav.left, 0, nav.right, nav.bottom);
            return insets;
        });
        return root;
    }

    /** The system bars that immersive mode hides. */
    @android.annotation.TargetApi(30)
    private int hiddenBars() {
        return keepsNavigationBar() ? WindowInsets.Type.statusBars() : WindowInsets.Type.systemBars();
    }

    /** Re-hides system bars if they stay visible unexpectedly, without fighting transient peeks or IME. */
    @android.annotation.TargetApi(30)
    private void installImmersiveInsetsListener() {
        View decor = getWindow().getDecorView();
        decor.setOnApplyWindowInsetsListener((v, insets) -> {
            if (hasWindowFocus() && !isInMultiWindowMode()
                    && (insets.isVisible(WindowInsets.Type.statusBars())
                        || (!keepsNavigationBar() && insets.isVisible(WindowInsets.Type.navigationBars())))
                    && !insets.isVisible(WindowInsets.Type.ime())) {
                v.removeCallbacks(reapplyImmersive);
                v.postDelayed(reapplyImmersive, readerMode ? IMMERSIVE_REHIDE_DELAY_MS / 4 : IMMERSIVE_REHIDE_DELAY_MS);
            } else {
                v.removeCallbacks(reapplyImmersive);
            }
            return v.onApplyWindowInsets(insets);
        });
    }

    @android.annotation.TargetApi(30)
    private boolean shouldRehideSystemBarsApi30() {
        View decor = getWindow().peekDecorView();
        WindowInsets insets = decor != null ? decor.getRootWindowInsets() : null;
        if (insets == null) return true;
        if (insets.isVisible(WindowInsets.Type.ime())) return false;
        return insets.isVisible(WindowInsets.Type.statusBars())
                || (!keepsNavigationBar() && insets.isVisible(WindowInsets.Type.navigationBars()));
    }

    /** Sticky immersive fullscreen: edge swipes reveal transient bars instead of exiting immediately. */
    private void applyImmersiveMode() {
        if (isFinishing() || isInPictureInPictureMode()) return;
        View decor = getWindow().peekDecorView();
        if (decor != null) decor.removeCallbacks(reapplyImmersive);
        if (Build.VERSION.SDK_INT >= 30) applyImmersiveApi30();
        else applyImmersiveLegacy();
    }

    @android.annotation.TargetApi(30)
    private void applyImmersiveApi30() {
        WindowInsetsController c = getWindow().getInsetsController();
        if (c == null) return;
        c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        int hide = hiddenBars();
        c.hide(hide);
        if (hide != WindowInsets.Type.systemBars()) c.show(WindowInsets.Type.navigationBars());
        if (hide != shownBarsApplied) {  // the setting changed: the panel's padding follows it
            shownBarsApplied = hide;
            View decor = getWindow().peekDecorView();
            if (decor != null) decor.requestApplyInsets();
        }
    }

    private int shownBarsApplied;

    @SuppressWarnings("deprecation")
    private void applyImmersiveLegacy() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }

    static final String PIP = "picture-in-picture";
    private boolean resumed;

    static boolean hasPip(android.content.Context c) {
        return c.getPackageManager().hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE);
    }

    private boolean wantsPip() {
        return Device.current(this) == Device.PHONE && getSharedPreferences("panel", MODE_PRIVATE).getBoolean(PIP, false);
    }

    // Use the displayed panel, excluding any letterboxing. The guest keeps its boot geometry.
    private android.app.PictureInPictureParams pipParams() {
        android.app.PictureInPictureParams.Builder b = new android.app.PictureInPictureParams.Builder();
        android.graphics.RectF bounds = new android.graphics.RectF();
        panel.screen(bounds);
        if (!bounds.isEmpty()) {
            int[] xy = new int[2];
            // Android 13 QPR1 and later add the window origin. On the first 13 release
            // Shell may instead fall back to the task bounds for an offset split pane.
            if (Build.VERSION.SDK_INT >= 33) panel.getLocationInWindow(xy);
            else panel.getLocationOnScreen(xy);
            bounds.offset(xy[0], xy[1]);
            android.graphics.Rect source = new android.graphics.Rect();
            bounds.round(source);
            // Stay just inside Android's supported interval of 1:2.39 to 2.39:1.
            int ratio = Math.round(10000f * bounds.width() / bounds.height());
            b.setAspectRatio(new android.util.Rational(Math.max(4200, Math.min(23800, ratio)), 10000));
            if (!source.isEmpty()) b.setSourceRectHint(source);
        }
        if (Build.VERSION.SDK_INT >= 31) b.setAutoEnterEnabled(wantsPip());
        return b.build();
    }

    private void updatePip() {
        if (Build.VERSION.SDK_INT < 31 || !resumed || panel == null || watch || !hasPip(this)
                || isFinishing() || isDestroyed() || isInPictureInPictureMode()) return;
        try { setPictureInPictureParams(pipParams()); }
        catch (IllegalStateException | IllegalArgumentException e) { android.util.Log.w("iDroid", "PiP unavailable", e); }
    }

    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        if (Build.VERSION.SDK_INT >= 31 || panel == null || watch || isFinishing()
                || isInPictureInPictureMode() || !hasPip(this) || !wantsPip()) return;
        try { enterPictureInPictureMode(pipParams()); }
        catch (IllegalStateException | IllegalArgumentException e) { android.util.Log.w("iDroid", "PiP unavailable", e); }
    }

    private void openCameraLink() {
        if (camera != null) return;
        try { camera = new CameraLink(this); }
        catch (java.io.IOException e) { android.util.Log.w("iDroidCamera", "Cannot serve camera", e); }
    }

    @Override
    public void onPictureInPictureModeChanged(boolean small, android.content.res.Configuration config) {
        super.onPictureInPictureModeChanged(small, config);
        // 画中画和窗口焦点回调的顺序因系统而异，缩小时立即停止采集。
        mic.focus(!small && resumed && hasWindowFocus());
        if (panel == null) return;
        if (quickActions != null) quickActions.setActive(resumed && !small);
        if (directTouch != null) directTouch.update();
        // The panel and audio stay connected until onStop. Release capture while minimized.
        if (small) {
            panel.cancelTouches();
            if (camera != null) { camera.close(); camera = null; }
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            // On while iOS's screen is (PanelView.onPower); off, Android's timeout applies.
            if (panel.isPanelOn()) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (resumed) {
                openCameraLink();
                applyImmersiveMode();
                updatePip();
            }
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (link != null) link.refreshDisplayRotation();
        syncMacDisplay();
        if (newConfig.densityDpi != lastDensityDpi) {
            lastDensityDpi = newConfig.densityDpi;
            if (panel != null) panel.onDensityChanged();
            if (watchCase != null) watchCase.onDensityChanged();
            if (mac && macRoot != null && macControls != null) rebuildMacControls();
        }
        if (mac && macControls != null) macControls.updateHardwareKeyboard(newConfig);
        if (panel != null && !mac && !watch) panel.syncRotation();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        syncMacDisplay();
        if (quickActions != null) quickActions.setActive(!isInPictureInPictureMode());
        mic.focus(hasWindowFocus() && !isInPictureInPictureMode());
        if (mac && panel != null) panel.reloadMacPrefs();
        if (mac && macControls != null) {
            macControls.reloadPrefs();
            macControls.updateHardwareKeyboard(getResources().getConfiguration());
        }
        if (panel != null && !isInPictureInPictureMode()) openCameraLink();
        updatePip();
        WindowBrightness.apply(this);
        applyImmersiveMode();
        screenReaderOn = Device.current(this).ios() && ScreenReader.on(this);
        pinIfAsked();
        if (directTouch != null) {
            directTouch.setActive(hasWindowFocus());
            DirectTouch.notice(this);
        }
    }

    @Override
    protected void onPause() {
        resumed = false;
        if (directTouch != null) directTouch.setActive(false);
        if (keyboard != null) keyboard.releaseAll(link);
        returnKey.cancel();
        View decor = getWindow().peekDecorView();
        if (decor != null) decor.removeCallbacks(reapplyImmersive);
        mic.focus(false);
        pendingQuickActions = false;
        if (quickActions != null) quickActions.setActive(false);
        super.onPause();
    }

    // The volume keys are the iPhone's. Both pressed together are its screenshot: the side button
    // with volume up (this device's power key is Android's, which no app is given). As the
    // second goes down, iOS has volume down let go and the side button and volume up pressed for
    // CHORD_TAP_MS, then let go: never held, so that holding both keys for Android's
    // accessibility shortcut does not reach iOS's power-off and Emergency SOS slider. Nothing
    // more is sent until both keys are up.
    private static final long CHORD_TAP_MS = 150;
    private boolean volUpHeld, volDownHeld, chord, iosVolUp, iosVolDown;
    // While a screen reader is on, volume down held for QUICK_HOLD_MS opens the quick actions
    // and does not reach iOS; a shorter press reaches iOS as a press when the key comes up.
    private static final long QUICK_HOLD_MS = 600;
    private boolean volDownPending;   // a volume down press not yet sent to iOS
    private boolean screenReaderOn;   // ScreenReader.on, as of the last onResume
    private boolean readerMode;       // a screen reader was on when this activity was made (iPhone and iPad)
    private final Runnable volDownHold = () -> {
        if (!volDownPending || !volDownHeld || chord) return;
        volDownPending = false;
        if (quickActions != null && hasWindowFocus()) {
            panel.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
            quickActions.show();
        }
    };

    private void volumeKey(boolean up, boolean down) {
        if (up) volUpHeld = down; else volDownHeld = down;
        if (chord) {
            if (!volUpHeld && !volDownHeld) chord = false;
            return;
        }
        if (down && volUpHeld && volDownHeld) {
            volumeHandler.removeCallbacks(volDownHold);
            volDownPending = false;
            chord = true;
            if (iosVolDown) link.key(PanelLink.USAGE_VOLUME_DOWN, false);
            iosVolDown = false;
            if (!iosVolUp) link.key(PanelLink.USAGE_VOLUME_UP, true);
            iosVolUp = false;
            link.key(PanelLink.USAGE_POWER, true);
            final PanelLink tapLink = link;
            volumeHandler.postDelayed(() -> {
                tapLink.key(PanelLink.USAGE_POWER, false);
                tapLink.key(PanelLink.USAGE_VOLUME_UP, false);
            }, CHORD_TAP_MS);
            return;
        }
        if (!up && screenReaderOn && quickActions != null) {
            if (down) {
                volDownPending = true;
                volumeHandler.postDelayed(volDownHold, QUICK_HOLD_MS);
            } else {
                volumeHandler.removeCallbacks(volDownHold);
                if (volDownPending) {
                    volDownPending = false;
                    link.key(PanelLink.USAGE_VOLUME_DOWN, true);
                    link.key(PanelLink.USAGE_VOLUME_DOWN, false);
                }
            }
            return;
        }
        link.key(up ? PanelLink.USAGE_VOLUME_UP : PanelLink.USAGE_VOLUME_DOWN, down);
        if (up) iosVolUp = down; else iosVolDown = down;
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        View decor = getWindow().peekDecorView();
        mic.focus(resumed && hasFocus && !isInPictureInPictureMode());
        if (hasFocus) GuestClipboard.onPanelFocus(this);
        if (directTouch != null) directTouch.setActive(hasFocus && resumed);
        if (hasFocus) {
            if (decor != null) decor.removeCallbacks(releaseKeysIfUnfocused);
            WindowBrightness.apply(this);
            if (pendingQuickActions) {
                pendingQuickActions = false;
                quickActions.show();
            }
            applyImmersiveMode();
        } else {
            returnKey.cancel();
            if (keyboard != null) keyboard.releaseAll(link);
            if (macControls != null) scheduleKeyRelease();
            if (decor != null) decor.removeCallbacks(reapplyImmersive);
        }
    }

    private android.widget.LinearLayout failureBar;  // Restart and Settings, while a boot has failed

    /** After the panel's state changes (main thread): Direct Touch, and the failure buttons. */
    private void onPanelChange() {
        if (directTouch != null) directTouch.update();
        boolean failed = panel.failed();
        if (failed && failureBar == null) {
            android.view.ViewGroup content = findViewById(android.R.id.content);
            if (content == null) return;
            Ui ui = new Ui(this);
            failureBar = new android.widget.LinearLayout(this);
            failureBar.setGravity(android.view.Gravity.CENTER);
            failureBar.setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(32));
            android.widget.Button restart = ui.button(failureBar, getString(R.string.access_restart), v -> restartAfterFailure());
            ui.primary(restart);
            ui.button(failureBar, getString(R.string.settings_title),
                    v -> startActivity(new android.content.Intent(this, SettingsActivity.class)
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)));
            content.addView(failureBar, new android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.Gravity.BOTTOM));
        }
        if (failureBar != null) failureBar.setVisibility(failed ? View.VISIBLE : View.GONE);
    }

    /** Boots the current system again after a failed boot. */
    private void restartAfterFailure() {
        if (failureBar != null) failureBar.setVisibility(View.GONE);
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {
            Kernel.switchTo(app, Device.current(app));
            Kernel.boot(app);
            runOnUiThread(() -> {
                if (!isFinishing() && !isDestroyed()) recreate();
            });
        }, "restart after failure").start();
    }

    /**
     * Screen pinning while a screen reader is on and the setting asks for it: Android's Home and
     * Recents do nothing, so a swipe at the bottom edge cannot leave iOS. Android asks to confirm.
     */
    private void pinIfAsked() {
        if (!screenReaderOn || !ScreenReader.pinWanted(this) || isInPictureInPictureMode()) return;
        android.app.ActivityManager am = getSystemService(android.app.ActivityManager.class);
        if (am != null && am.getLockTaskModeState() != android.app.ActivityManager.LOCK_TASK_MODE_NONE) return;
        try {
            startLockTask();
        } catch (RuntimeException e) {
            android.util.Log.w("iDroid", "screen pinning unavailable", e);
        }
    }

    /** True while iDroid is pinned (pinIfAsked). */
    boolean pinned() {
        android.app.ActivityManager am = getSystemService(android.app.ActivityManager.class);
        return am != null && am.getLockTaskModeState() != android.app.ActivityManager.LOCK_TASK_MODE_NONE;
    }

    /** Ends screen pinning, so that another task (Settings, another app) can open. */
    void unpin() {
        if (!pinned()) return;
        try {
            stopLockTask();
        } catch (RuntimeException e) {
            android.util.Log.w("iDroid", "stopLockTask", e);
        }
    }

    /** Leaves iOS for Android: ends pinning and moves iDroid to the background. */
    void leave() {
        unpin();
        moveTaskToBack(true);
    }

    /** True when touches on the iOS screen can go to iOS while a screen reader is on (DirectTouch). */
    boolean directTouchAvailable() {
        return directTouch != null && directTouch.available();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (directTouch != null) directTouch.setStarted(true);
        if (displayManager != null && !mac && !watch) displayManager.registerDisplayListener(displayListener, volumeHandler);
        if (panel != null && !mac && !watch) panel.syncRotation();
        final android.content.Context app = getApplicationContext();
        final PanelLink startLink = link;
        // Seed the phone's ringer position before starting the boot thread so
        // PanelLink's connect handshake never sends its default (ring=true) ahead
        // of the actual Android ringer mode (#1103).
        startLink.ringer(audio.getRingerMode() == android.media.AudioManager.RINGER_MODE_NORMAL);
        boolean accessibilityAudio = Device.current(this).ios() && ScreenReader.accessibilityAudio(this);
        volumeStream = accessibilityAudio ? android.media.AudioManager.STREAM_ACCESSIBILITY
                : android.media.AudioManager.STREAM_MUSIC;
        maxVolume = Math.max(1, audio.getStreamMaxVolume(volumeStream));
        // While a screen reader is on, the track keeps running between VoiceOver's utterances.
        final AudioLink startSound = new AudioLink(accessibilityAudio,
                Device.current(this).ios() && ScreenReader.on(this) ? 30_000 : 0);
        sound = startSound;
        syncMacDisplay();
        new Thread(() -> {  // (it looks for a running system over the network first)
            boolean first = Setup.firstBoot(app);  // before the boot: it makes what tells
            BootStats previous = Kernel.stats;
            Kernel.State state = Kernel.boot(app);
            BootStats current = Kernel.stats;
            panel.observe(startLink, current, previous != current);
            int port = Kernel.panelPort;
            if (state != Kernel.State.FAILED && port > 0) {
                startLink.start(port);
                startSound.start(port + 1);
            }
            if (homeReady != null) homeReady.start();  // after the boot: a new one has removed what the last said
            if (state == Kernel.State.FAILED)
                panel.setStatus(Device.current(app).words(app.getString(R.string.status_failed)).toString(),
                        app.getString(R.string.status_failed_detail));
            else if (first) {
                panel.clearFailure();  // a first boot on its way is not the failure the last one left
                panel.setStatus(app.getString(R.string.status_first_boot), app.getString(R.string.status_first_boot_detail));
            }
            else if (Kernel.started())
                panel.clearFailure();  // a new system: the failure the last boot ended with is not its own
            if (state == Kernel.State.RUNNING) BackgroundService.start(app);  // iOS keeps running while the app is elsewhere
            else BackgroundService.stop();
            if (state == Kernel.State.RUNNING && Kernel.started()) watchBoot(app);
        }, "boot").start();
        if (!isInPictureInPictureMode()) openCameraLink();
        haptics = HapticLink.open(this, startSound::outputLatencyMs);
        volume = new VolumeLink(new java.io.File(Kernel.home(this), "volume.sock").getPath(),
                this::onGuestVolume, mac ? this::syncMacVolume : null);
        volume.start();
        // Android remembers each output's volume. On iOS, let volumePoll report
        // the new level instead of copying the speaker level to a headset.
        if (mac || watch) audio.registerAudioDeviceCallback(deviceCallback, volumeHandler);
        volumeHandler.postDelayed(volumePoll, 1000);
        android.content.IntentFilter ringer = new android.content.IntentFilter(android.media.AudioManager.RINGER_MODE_CHANGED_ACTION);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(ringerMode, ringer, android.content.Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(ringerMode, ringer);
        if (macExternal != null) macExternal.start();
        if (Device.current(this).ios()) LocationLink.start(this);  // while iDroid is in front (where the permission is granted)
    }

    /**
     * The phone's ringer mode, as iOS's ring/silent switch: silent or vibrate is the switch at
     * silent. A phone with no switch would otherwise be taken for one at silent.
     */
    private final android.content.BroadcastReceiver ringerMode = new android.content.BroadcastReceiver() {
        @Override
        public void onReceive(android.content.Context context, android.content.Intent intent) {
            link.ringer(audio.getRingerMode() == android.media.AudioManager.RINGER_MODE_NORMAL);
        }
    };

    /**
     * A boot that ends after it started: ikernel is up, then its first process, launchd, exits
     * (a guest process trapped, a daemon crash-looped until the system gave up) and the panel
     * never answers. The panel used to keep the boot screen, and the reason stayed in
     * files/ikernel.log, where only adb found it. This watches the system this app process
     * started for five minutes and, when it ends, says so with the log's last word on it
     * (Kernel.why: the guest process and its signal, launchd's status).
     */
    private void watchBoot(android.content.Context app) {
        final int boot = Kernel.generation();  // this boot's: another one's end is not this one's
        // A watcher of an earlier boot may still be alive (its report is dropped by Kernel.report):
        // that is not a reason to leave this boot unwatched.
        if (bootWatch != null && bootWatch.isAlive() && bootWatched == boot) return;
        bootWatched = boot;
        bootWatch = new Thread(() -> {
            for (int i = 0; i < 150; i++) {
                android.os.SystemClock.sleep(2000);
                if (!Kernel.ended()) continue;
                Kernel.report(boot, BackgroundService::stop);  // this boot's system is gone
                String why = Kernel.why(app);
                Kernel.report(boot, () -> panel.showFailure(  // unless a later boot took over
                        Device.current(app).words(app.getString(R.string.status_failed)).toString(),
                        why != null ? why : app.getString(R.string.status_failed_detail)));
                return;
            }
        }, "boot-watch");
        bootWatch.start();
    }

    private final android.os.Handler volumeHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    /** The phone's own volume, to iOS: only a change, and not while iOS's is landing. */
    private final Runnable volumePoll = new Runnable() {
        @Override
        public void run() {
            panel.sampleFrames();
            float v = audio.getStreamVolume(volumeStream) / (float) maxVolume;
            boolean landing = android.os.SystemClock.uptimeMillis() - guestAt < 1500;
            if (!landing && (sentVolume < 0 || Math.abs(v - sentVolume) > 0.5f / maxVolume)) {
                sentVolume = v;
                VolumeLink l = volume;
                if (l != null) l.set(v);
            }
            volumeHandler.postDelayed(this, 1000);
        }
    };

    /** Retain the existing route-change policy on macOS and watchOS. */
    private final android.media.AudioDeviceCallback deviceCallback = new android.media.AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(android.media.AudioDeviceInfo[] added) { applyGuestVolume(); }
        @Override public void onAudioDevicesRemoved(android.media.AudioDeviceInfo[] removed) { applyGuestVolume(); }
    };

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == CameraLink.REQUEST && camera != null)
            camera.permissionResult(results.length != 0 && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED);
        else if (request == LocationLink.REQUEST && Device.current(this).ios())
            LocationLink.start(this);
    }

    /** Seeds macOS with Android's current media volume whenever the volume link connects. */
    private void syncMacVolume() {
        float v = audio.getStreamVolume(volumeStream) / (float) maxVolume;
        sentVolume = v;
        VolumeLink l = volume;
        if (l != null) l.set(v);
    }

    /**
     * iOS's volume: the phone's media volume follows it, so the sound heard is the volume the
     * iOS HUD shows (the keys are iOS's, and its HUD is the one that appears).
     */
    private void onGuestVolume(float v) {
        guestVolume = v;
        guestAt = android.os.SystemClock.uptimeMillis();
        sentVolume = v;  // what the phone has now came from iOS
        applyGuestVolume();
    }

    /** Apply a guest volume change to Android's current media stream. */
    private void applyGuestVolume() {
        float v = guestVolume;
        if (v < 0) return;
        int step = Math.round(v * maxVolume);
        if (step < 0) step = 0;
        if (step > maxVolume) step = maxVolume;
        if (audio.getStreamVolume(volumeStream) != step)
            audio.setStreamVolume(volumeStream, step, 0);
    }

    @Override
    protected void onStop() {
        if (directTouch != null) directTouch.setStarted(false);
        View decor = getWindow().peekDecorView();
        if (decor != null) decor.removeCallbacks(releaseKeysIfUnfocused);
        if (macControls != null) macControls.releaseAllKeys();
        LocationLink.stop(this);
        if (displayManager != null) displayManager.unregisterDisplayListener(displayListener);
        if (camera != null) { camera.close(); camera = null; }
        if (haptics != null) { haptics.close(); haptics = null; }
        volumeHandler.removeCallbacks(volumePoll);
        panel.sampleFrames();
        if (mac || watch) audio.unregisterAudioDeviceCallback(deviceCallback);
        unregisterReceiver(ringerMode);
        if (volume != null) volume.stop();
        if (sound != null) sound.stop();
        link.stop();
        if (homeReady != null) homeReady.stop();
        if (macExternal != null) macExternal.stop();
        link = new PanelLink(panel, this);
        volUpHeld = volDownHeld = chord = iosVolUp = iosVolDown = volDownPending = false;  // the new link's server has none down
        volumeHandler.removeCallbacks(volDownHold);
        panel.setLink(link);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (Kernel.onEnd == end) Kernel.onEnd = null;
        if (mac && isFinishing()) MacExternalDisplay.setLaunchDisplayId(android.view.Display.DEFAULT_DISPLAY);
        super.onDestroy();
    }
}
