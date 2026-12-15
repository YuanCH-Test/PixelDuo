/*
 * Copyright (C) 2026 ColorDuo / PixelDuo contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package io.github.yixing233.hyperduo;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;
import android.net.wifi.SupplicantState;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.Looper;
import android.telephony.SignalStrength;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.ImageView;
import android.widget.LinearLayout;

import java.lang.ref.WeakReference;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * PixelOS (AOSP SystemUI, Android 17 / API 37) adapter.
 *
 * <p>PixelOS's status bar is the stock AOSP one: {@code status_bar.xml} holds a
 * {@code system_icons} LinearLayout whose {@code StatusIconContainer}
 * ({@code statusIcons}) receives the battery, Wi-Fi and mobile views. The
 * battery is a Compose host bound by {@code UnifiedBatteryViewBinder}; Wi-Fi and
 * mobile are the View-based {@code ModernStatusBarWifiView} /
 * {@code ModernStatusBarMobileView}. Those class names do not exist in ColorOS,
 * and the ColorOS {@code com.oplus.*} classes do not exist here, so the
 * ColorOS adapter is never installed on this ROM.
 *
 * <p>This adapter keeps ColorDuo's renderer, settings UI and state machine
 * unchanged and only supplies the PixelOS side: it adds one {@link ImageView}
 * to the status icons row that paints the shared trio glyph, hides the native
 * battery / Wi-Fi / mobile views while the module owns the row, and feeds the
 * state machine from the Android framework (sticky battery broadcast,
 * WifiManager, telephony) instead of from ColorOS view models.
 */
final class PixelHooks {
    private static final String PHONE_BAR = "com.android.systemui.statusbar.phone.PhoneStatusBarView";
    private static final String KEYGUARD_BAR = "com.android.systemui.statusbar.phone.KeyguardStatusBarView";
    private static final String STATUS_ICON_CONTAINER =
            "com.android.systemui.statusbar.phone.StatusIconContainer";
    private static final String STATUS_ICON_VIEW =
            "com.android.systemui.statusbar.StatusBarIconView";
    private static final String BATTERY_CONTROLLER =
            "com.android.systemui.statusbar.policy.BatteryControllerImpl";
    private static final String SHADE_HEADER =
            "com.android.systemui.shade.ShadeHeaderController";

    /**
     * The level and charging state SystemUI itself is working from.
     *
     * <p>Read off {@code BatteryControllerImpl.mLevel} rather than asked of the
     * platform: this is a ported ROM, and the battery HAL answers {@code
     * BATTERY_PROPERTY_CAPACITY} with nothing while SystemUI still draws a correct
     * percentage. Whatever the system trusts is therefore the only reading worth
     * reproducing here. -1 means "the controller has not answered yet".
     */
    /**
     * The controller instance that most recently reported a real battery update.
     *
     * <p>The level is read live off this instance rather than copied into a static
     * cell. SystemUI builds more than one BatteryControllerImpl (status bar, keyguard,
     * shade) and each starts at mLevel = 0; copying let a freshly built one write
     * that 0 over a good reading from another, which is exactly how the glyph drew
     * 0 % while the sampler had 66.
     *
     * <p>Held weakly: the controller outlives this module and must not be kept alive.
     */
    private static WeakReference<Object> sController = new WeakReference<>(null);
    private static volatile java.lang.reflect.Field sLevelField;
    private static volatile java.lang.reflect.Field sChargingField;
    private static volatile java.lang.reflect.Field sPluggedField;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Map<View, Host> HOSTS = new WeakHashMap<>();
    private static volatile boolean installed;
    private static Context context;
    private static Class<?> phoneBarClass;
    private static Class<?> keyguardBarClass;
    private static boolean refreshQueued;

    private PixelHooks() {}

    static boolean isInstalled() { return installed; }

    // ---------------------------------------------------------------- install

    static void install(HookRuntime module, ClassLoader loader) {
        phoneBarClass = Refl.cls(PHONE_BAR, loader);
        keyguardBarClass = Refl.cls(KEYGUARD_BAR, loader);
        if (phoneBarClass == null) {
            throw new IllegalStateException("PixelOS status bar classes unavailable");
        }
        TrioHooks.useLogger(module);
        TrioConfig.install(module);
        installed = true;
        TrioConfig.addListener(PixelHooks::invalidateHosts);

        int count = 0;
        // The bar's children (system_icons, statusIcons, the combo views) are set up
        // during inflation; onFinishInflate is the first point the whole row exists.
        count += hookInflate(module, phoneBarClass);
        if (keyguardBarClass != null) count += hookInflate(module, keyguardBarClass);
        // Wi-Fi / mobile combos and the Compose battery may be added after inflation.
        Class<?> container = Refl.cls(STATUS_ICON_CONTAINER, loader);
        if (container != null) {
            Method added = Refl.method(container, "onViewAdded", View.class);
            count += after(module, added, call -> {
                if (call.args.length > 0 && call.args[0] instanceof View) {
                    adopt((View) call.args[0]);
                }
            });
        }
        // The colour SystemUI paints its icons in. On PixelOS the status bar's
        // Wi-Fi / mobile views descend from ModernStatusBarView (not
        // StatusBarIconView), so hook both families; either one dispatches the
        // bar's icon colour when the background changes.
        Class<?> modernView = Refl.cls(
                "com.android.systemui.statusbar.pipeline.shared.ui.view.ModernStatusBarView", loader);
        count += hookTint(module, modernView);
        Class<?> iconView = Refl.cls(STATUS_ICON_VIEW, loader);
        count += hookTint(module, iconView);
        // Re-hide native views SystemUI's binders show again after we hid them.
        Method visibility = Refl.method(View.class, "setVisibility", int.class);
        count += around(module, visibility, call -> {
            if (!(call.receiver instanceof View)) return;
            View view = (View) call.receiver;
            if (call.args.length != 1 || !(call.args[0] instanceof Integer)) return;
            if ((Integer) call.args[0] == View.GONE) return;
            if (!TrioConfig.get().enabled) return;
            // Battery is matched by shape as well as by the recorded set, because
            // the keyguard re-shows its capsule when a charger is connected and
            // that happens on a view the sweep may not have reached yet.
            if (isHiddenByHost(view) || (isBatteryView(view) && isOnHostedSurface(view))) {
                call.args[0] = View.GONE;
                // Remember it here too: a battery the system re-shows during a
                // lock transition reaches this path before any host owns the new
                // tree, so the recan in invalidateHosts needs the name already.
                synchronized (HIDDEN) { HIDDEN.add(view); }
                view.post(PixelHooks::invalidateHosts);
            }
        }, null);
        // The keyguard re-evaluates what it shows on every lock/unlock transition,
        // and puts its battery back while doing so. Re-apply after each of those
        // passes rather than relying on the visibility intercept alone: during a
        // re-inflate the new tree has no host yet, so the intercept has nothing to
        // scope itself to and lets the write through.
        Class<?> keyguard = Refl.cls(
                "com.android.systemui.statusbar.phone.KeyguardStatusBarViewController", loader);
        if (keyguard != null) {
            for (String name : new String[] {"updateViewState", "onViewAttached",
                    "animateKeyguardStatusBarIn"}) {
                Method m = Refl.methodDeep(keyguard, name);
                count += after(module, m, call -> invalidateHosts());
            }
        }
        // The QS header is a separate view tree with its own icon container; the
        // status bar hooks never see it, so it needs a host of its own.
        Class<?> shadeHeader = Refl.cls(SHADE_HEADER, loader);
        if (shadeHeader != null) count += hookShadeHeader(module, shadeHeader);
        // The battery reading SystemUI itself uses. Hooked on the receiver so the
        // values are taken as they are updated, not polled from a stale field.
        Class<?> controller = Refl.cls(BATTERY_CONTROLLER, loader);
        if (controller != null) {
            count += hookBatteryController(module, controller);
        }
        TrioHooks.log(TrioHooks.LOG_INFO,
                "PixelOS adapter installed, hooks=" + count + " phoneBar=" + phoneBarClass.getName());
    }

    /**
     * Attaches a host to the pull-down header.
     *
     * <p>The header is a MotionLayout of its own: it carries a second statusIcons
     * container and its own battery view, none of which are descendants of the
     * status bar view.
     */
    private static int hookShadeHeader(HookRuntime module, Class<?> header) {
        Method init = Refl.methodDeep(header, "onInit");
        return after(module, init, call -> {
            try {
                Object self = call.receiver;
                Object root = Refl.get(HEADER_FIELD(self == null ? null : self.getClass()), self);
                if (!(root instanceof View)) return;
                ViewGroup headerRoot = (ViewGroup) root;
                View rows = headerRoot.findViewById(resId(headerRoot, "hover_system_icons_container"));
                if (rows == null) rows = headerRoot.findViewById(resId(headerRoot, "statusIcons"));
                if (rows == null) rows = headerRoot;
                Host host = host(rows);
                host.bar = headerRoot;
                host.capture();
                host.apply();
            } catch (Throwable error) {
                TrioHooks.log(TrioHooks.LOG_WARN, "PixelOS shade header setup failed: " + error);
            }
        });
    }

    /** The header field of ShadeHeaderController, cached. */
    private static final Map<Class<?>, java.lang.reflect.Field> HEADER_FIELDS = new HashMap<>();

    private static java.lang.reflect.Field HEADER_FIELD(Class<?> type) {
        if (type == null) return null;
        synchronized (HEADER_FIELDS) {
            if (!HEADER_FIELDS.containsKey(type)) {
                HEADER_FIELDS.put(type, Refl.field(type, "header"));
            }
            return HEADER_FIELDS.get(type);
        }
    }

    private static int hookBatteryController(HookRuntime module, Class<?> controller) {
        final java.lang.reflect.Field levelField = Refl.field(controller, "mLevel");
        final java.lang.reflect.Field chargingField = Refl.field(controller, "mCharging");
        final java.lang.reflect.Field pluggedField = Refl.field(controller, "mPluggedIn");
        final java.lang.reflect.Field receivedField = Refl.field(controller, "mHasReceivedBattery");
        if (levelField == null) {
            TrioHooks.log(TrioHooks.LOG_WARN, "PixelOS: BatteryControllerImpl.mLevel missing");
            return 0;
        }
        sLevelField = levelField;
        sChargingField = chargingField;
        sPluggedField = pluggedField;
        // onReceive runs on the broadcast for every battery update; the level on
        // the instance is already current by the time the after callback runs.
        Method receive = Refl.methodDeep(controller, "onReceive",
                android.content.Context.class, android.content.Intent.class);
        int count = after(module, receive, call -> publishBattery(call.receiver,
                levelField, chargingField, pluggedField, receivedField));
        // fireBatteryLevelChanged is what pushes the value out to the UI; reading it
        // there as well covers a ROM whose onReceive is inlined away.
        Method fire = Refl.methodDeep(controller, "fireBatteryLevelChanged");
        count += after(module, fire, call -> publishBattery(call.receiver,
                levelField, chargingField, pluggedField, receivedField));
        return count;
    }

    /**
     * Remembers which controller instance is the live one.
     *
     * <p>Only an instance that has actually received a battery update qualifies, so
     * a freshly constructed one cannot displace a controller that already knows the
     * level; and a 0 from a second instance never displaces a non-zero reading.
     */
    private static void publishBattery(Object controller, java.lang.reflect.Field levelField,
                                       java.lang.reflect.Field chargingField,
                                       java.lang.reflect.Field pluggedField,
                                       java.lang.reflect.Field receivedField) {
        try {
            if (controller == null) return;
            if (!Refl.getBool(receivedField, controller, true)) return;
            int level = Refl.getInt(levelField, controller, -1);
            if (level < 0 || level > 100) return;
            Object current = sController.get();
            if (current != null && current != controller && level == 0) return;
            sController = new WeakReference<>(controller);
        } catch (Throwable ignored) {
            // keep the last binding
        }
    }

    /** The live level from the controller, or -1 when it cannot be read. */
    private static int liveSystemLevel() {
        Object controller = sController.get();
        java.lang.reflect.Field level = sLevelField;
        if (controller == null || level == null) return -1;
        int value = Refl.getInt(level, controller, -1);
        return (value < 0 || value > 100) ? -1 : value;
    }

    private static boolean liveSystemCharging() {
        Object controller = sController.get();
        if (controller == null) return false;
        return Refl.getBool(sChargingField, controller, false)
                || Refl.getBool(sPluggedField, controller, false);
    }

    private static int hookTint(HookRuntime module, Class<?> viewClass) {
        if (viewClass == null) return 0;
        int count = 0;
        Method dark = Refl.methodDeep(viewClass, "onDarkChanged",
                ArrayList.class, float.class, int.class);
        count += after(module, dark, call -> {
            if (call.args.length == 3 && call.args[2] instanceof Integer) {
                onIconTint((View) call.receiver, (Integer) call.args[2]);
            }
        });
        Method contrast = Refl.methodDeep(viewClass, "onDarkChangedWithContrast",
                ArrayList.class, int.class, int.class);
        count += after(module, contrast, call -> {
            if (call.args.length == 3 && call.args[2] instanceof Integer) {
                onIconTint((View) call.receiver, (Integer) call.args[2]);
            }
        });
        return count;
    }

    private static int hookInflate(HookRuntime module, Class<?> barClass) {
        Method inflate = Refl.methodDeep(barClass, "onFinishInflate");
        return around(module, inflate, null, call -> {
            if (call.receiver instanceof View) onBarReady((View) call.receiver);
        });
    }

    private static int after(HookRuntime module, Executable method, HookRuntime.Step callback) {
        return around(module, method, null, call -> {
            if (call.throwable == null) callback.run(call);
        });
    }

    private static int around(HookRuntime module, Executable method,
                              HookRuntime.Step before, HookRuntime.Step after) {
        if (method == null) return 0;
        try {
            method.setAccessible(true);
            module.hook(method, "pixelduo:" + method.toGenericString(),
                    before == null ? null : call -> before.run(call),
                    after == null ? null : call -> after.run(call));
            return 1;
        } catch (Throwable error) {
            TrioHooks.log(TrioHooks.LOG_WARN, "PixelOS skip " + method.getName() + ": " + error);
            return 0;
        }
    }

    // ------------------------------------------------------------- row finding

    private static void onBarReady(View bar) {
        try {
            View row = bar.findViewById(resId(bar, "system_icons"));
            if (row == null) return;
            Host host = host(row);
            host.bar = bar;
            host.capture();
            host.apply();
        } catch (Throwable error) {
            // Never let adapter work escape into SystemUI's inflation pass: an
            // exception here is a crash loop, which is what LSPosed safety mode
            // exists to stop.
            TrioHooks.log(TrioHooks.LOG_WARN, "PixelOS bar setup failed: " + error);
        }
    }

    private static void adopt(View view) {
        View bar = null;
        for (ViewParent p = view.getParent(); p instanceof View; p = p.getParent()) {
            View v = (View) p;
            if (isBar(v)) { bar = v; break; }
        }
        if (bar != null) onBarReady(bar);
        else invalidateHosts();
    }

    private static boolean isBar(View v) {
        return (phoneBarClass != null && phoneBarClass.isInstance(v))
                || (keyguardBarClass != null && keyguardBarClass.isInstance(v));
    }

    private static final Map<String, Integer> IDS = new HashMap<>();

    /** {@code mIconColor} per concrete icon-view class, resolved once. */
    private static final Map<Class<?>, java.lang.reflect.Field> ICON_COLOUR = new HashMap<>();

    private static java.lang.reflect.Field iconColourField(Class<?> type) {
        synchronized (ICON_COLOUR) {
            if (ICON_COLOUR.containsKey(type)) return ICON_COLOUR.get(type);
            java.lang.reflect.Field f = Refl.field(type, "mIconColor");
            ICON_COLOUR.put(type, f);
            return f;
        }
    }

    private static int resId(View view, String name) {
        if (view == null) return 0;
        Integer cached = IDS.get(name);
        if (cached != null) return cached;
        try {
            int id = view.getResources().getIdentifier(name, "id", "com.android.systemui");
            // Do not cache a miss: resources may not be ready on the first call.
            if (id != 0) IDS.put(name, id);
            return id;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static Host host(View row) {
        Host host = HOSTS.get(row);
        if (host == null) {
            host = new Host(row);
            HOSTS.put(row, host);
            row.addOnAttachStateChangeListener(host);
        }
        return host;
    }

    // ---------------------------------------------------------------- ink/tint

    private static void onIconTint(View icon, int colour) {
        if (colour == 0) return;
        for (Host host : hosts()) {
            if (host.owns(icon)) {
                if (host.ink != colour) {
                    host.ink = colour;
                    TrioState.ADAPTER_INK.put(host.glyphView, colour);
                    host.glyphView.invalidate();
                }
            }
        }
    }

    /**
     * Views this module has hidden. A flat static set rather than a scan of the
     * hosts: this runs on every {@code View.setVisibility} in SystemUI, which is
     * one of the hottest paths in the process.
     */
    private static final Set<View> HIDDEN = java.util.Collections.newSetFromMap(
            new WeakHashMap<View, Boolean>());

    /**
     * Whether this view is a battery indicator, judged from the view alone.
     *
     * <p>Used on the visibility write path, where there is no host to ask: the
     * keyguard's own controller re-shows its battery when charging starts, and that
     * write has to be refused regardless of which surface it came from.
     */
    private static boolean isBatteryView(View v) {
        for (Class<?> c = v.getClass(); c != null && c != View.class; c = c.getSuperclass()) {
            final String name = c.getName();
            if (name.contains("BatteryMeter") || name.contains("StatusBarBattery")
                    || name.contains("UnifiedBattery")) return true;
        }
        int id = v.getId();
        if (id != View.NO_ID) {
            try {
                String entry = v.getResources().getResourceEntryName(id);
                if (entry != null) {
                    entry = entry.toLowerCase();
                    if (entry.contains("battery")) return true;
                }
            } catch (Throwable ignored) {}
        }
        return false;
    }

    /**
     * Whether a view lives under a bar that this module already hosts.
     *
     * <p>Scopes the battery suppression to the surfaces whose icons the glyph
     * replaces. Without it, every battery view in the process would be forced GONE,
     * including ones outside any status bar.
     */
    private static boolean isOnHostedSurface(View v) {
        for (ViewParent p = v.getParent(); p instanceof View; p = p.getParent()) {
            View ancestor = (View) p;
            if (isBar(ancestor)) return true;
            synchronized (HOSTS) {
                if (HOSTS.containsKey(ancestor)) return true;
            }
        }
        return false;
    }

    private static boolean isHiddenByHost(View v) {
        synchronized (HIDDEN) {
            return HIDDEN.contains(v);
        }
    }

    private static List<Host> hosts() {
        synchronized (HOSTS) {
            return new ArrayList<>(HOSTS.values());
        }
    }

    static void invalidateHosts() {
        synchronized (PixelHooks.class) {
            if (refreshQueued) return;
            refreshQueued = true;
        }
        MAIN.post(() -> {
            synchronized (PixelHooks.class) { refreshQueued = false; }
            for (Host host : hosts()) {
                host.nextSample = 0;
                try { host.apply(); } catch (Throwable error) { host.fail(error); }
            }
        });
    }

    // ============================================================== the host

    private static final class Host implements View.OnAttachStateChangeListener {
        final View row;              // system_icons LinearLayout
        View bar;
        final ImageView glyphView;
        final Glyph glyph;
        final TrioState state;
        final Set<View> nativeHidden = java.util.Collections.newSetFromMap(
                new IdentityHashMap<View, Boolean>());
        final Map<View, Integer> nativeVisibility = new IdentityHashMap<>();
        int ink;
        boolean active;
        boolean failed;
        long nextSample;
        int batteryLevel = -1;
        int lastLoggedLevel = Integer.MIN_VALUE;
        long nextStateLog;

        Host(View row) {
            this.row = row;
            glyphView = new ImageView(row.getContext());
            glyphView.setScaleType(ImageView.ScaleType.FIT_XY);
            glyphView.setAdjustViewBounds(false);
            glyphView.setVisibility(View.GONE);
            glyph = new Glyph(this);
            glyphView.setImageDrawable(glyph);
            state = new TrioState(glyphView);
        }

        boolean owns(View v) {
            if (glyphView == null || bar == null) return false;
            if (v == bar || v == row) return false;
            for (ViewParent p = v.getParent(); p instanceof View; p = p.getParent()) {
                if (p == bar) return true;
            }
            return false;
        }

        void capture() {
            if (glyphView.getParent() != null) return;
            // The glyph goes into the row (system_icons), never into statusIcons:
            // StatusIconContainer.onMeasure casts EVERY child to
            // StatusIconDisplayable, so a plain ImageView added there is a
            // ClassCastException inside the measure pass and a SystemUI crash loop.
            if (!(row instanceof ViewGroup)) return;
            ViewGroup parent = (ViewGroup) row;
            // Never add a child from inside a measure/layout pass.
            if (parent.isInLayout()) return;
            View icons = row.findViewById(resId(row, "statusIcons"));
            // The battery is the right-most status icon on PixelOS, so the glyph
            // belongs AFTER the icon container, not before it.
            int index = parent.getChildCount();
            if (icons != null) {
                int at = parent.indexOfChild(icons);
                if (at >= 0) index = at + 1;
            }
            // Let the container pick its own LayoutParams subclass: system_icons is
            // a LinearLayout on this ROM, but the adapter must not assume it.
            parent.addView(glyphView, index, new ViewGroup.LayoutParams(dp(24), dp(20)));
        }

        int dp(int value) {
            float density = row.getResources().getDisplayMetrics().density;
            return Math.round(value * density);
        }

        void apply() {
            if (failed) return;
            boolean wanted = TrioConfig.get().enabled
                    && row.isAttachedToWindow() && row.getVisibility() == View.VISIBLE;
            if (!wanted) {
                restore();
                return;
            }
            capture();
            captureContext();
            sample();
            active = true;
            glyphView.setVisibility(View.VISIBLE);
            hideNative();
            updateGlyphSize();
            glyphView.invalidate();
        }

        void captureContext() {
            if (context == null) {
                Context app = row.getContext().getApplicationContext();
                context = app == null ? row.getContext() : app;
                TrioState.attachContext(context);
            }
        }

        /** Reads the Android framework state into TrioState and the shared statics. */
        void sample() {
            final long now = android.os.SystemClock.elapsedRealtime();
            if (now >= nextSample || batteryLevel < 0) {
                nextSample = now + 1000L;
                sampleNow();
            }
            sampleIconColour();
            publishState();
        }

        private void sampleNow() {
            final Context ctx = context;
            if (ctx == null) return;
            sampleBattery(ctx);
            try {
                Object pm = ctx.getSystemService(Context.POWER_SERVICE);
                Object v = Refl.callByName(pm, "isPowerSaveMode");
                if (v instanceof Boolean) state.powerSave = (Boolean) v;
            } catch (Throwable ignored) {}
            try {
                WifiManager wm = (WifiManager) ctx.getApplicationContext()
                        .getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    WifiInfo info = wm.getConnectionInfo();
                    boolean connected = info != null && info.getNetworkId() != -1
                            && SupplicantState.COMPLETED.equals(info.getSupplicantState());
                    if (connected) {
                        int level = wm.calculateSignalLevel(info.getRssi(), 5);
                        TrioState.sWifiLevel = Math.max(0, Math.min(4, level));
                        TrioState.sWifiPresent = true;
                        String std = wifiStandard(info);
                        if (!std.equals(TrioState.sWifiStandard)) TrioState.sWifiStandard = std;
                    } else {
                        Boolean live = WifiPresence.connectedSnapshot();
                        boolean present = live != null && live.booleanValue();
                        TrioState.sWifiPresent = present;
                        if (!present) { TrioState.sWifiLevel = -1; TrioState.sWifiStandard = ""; }
                    }
                }
            } catch (Throwable ignored) {}
            try {
                sampleSlots(ctx);
            } catch (Throwable ignored) {}
        }

        /**
         * Reads the battery level and charging state.
         *
         * <p>Three sources, tried in order, because each one can be empty on a
         * given ROM while the others still answer:
         * BATTERY_PROPERTY_CAPACITY (a direct query, independent of any broadcast),
         * the sticky ACTION_BATTERY_CHANGED intent (the AOSP path, which silently
         * carries no extras on some builds), and finally the charge counter over
         * the design capacity.
         *
         * <p>A level none of them can answer stays -1 rather than becoming 0: zero
         * is a real reading, and drawing it would misreport a full battery as dead.
         */
        private void sampleBattery(Context ctx) {
            // SystemUI's own reading first: on a ported ROM the battery HAL can
            // answer nothing while the system still draws a correct percentage.
            final int system = liveSystemLevel();
            if (system >= 0) {
                batteryLevel = system;
                state.charging = liveSystemCharging();
                state.low = batteryLevel <= 15;
                TrioState.sChargingAttached = state.charging;
                logBattery("controller", system);
                return;
            }
            final BatteryManager bm = ctx.getSystemService(BatteryManager.class);
            int percent = -1;
            int status = BatteryManager.BATTERY_STATUS_UNKNOWN;
            int plugged = 0;
            try {
                Intent sticky = ctx.registerReceiver(null,
                        new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                if (sticky != null) {
                    int level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                    int scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
                    if (level >= 0 && scale > 0) {
                        percent = Math.round(level * 100f / scale);
                    }
                    status = sticky.getIntExtra(BatteryManager.EXTRA_STATUS,
                            BatteryManager.BATTERY_STATUS_UNKNOWN);
                    plugged = sticky.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
                }
            } catch (Throwable ignored) {}
            if (percent < 0 && bm != null) {
                try {
                    int capacity = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
                    if (capacity >= 0 && capacity <= 100) percent = capacity;
                } catch (Throwable ignored) {}
            }
            if (percent < 0) {
                // Last resort: the remaining charge over the pack's own design
                // capacity, which is the pairing the counter property is defined by.
                try {
                    long remaining = bm.getLongProperty(
                            BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER);
                    long design = batteryDesignMicroAmpHours(ctx);
                    if (remaining > 0 && design > 0) {
                        percent = (int) Math.round(100d * remaining / design);
                        if (percent < 0) percent = 0;
                        if (percent > 100) percent = 100;
                    }
                } catch (Throwable ignored) {}
            }
            try {
                if (status == BatteryManager.BATTERY_STATUS_UNKNOWN && plugged == 0
                        && bm != null && bm.isCharging()) {
                    status = BatteryManager.BATTERY_STATUS_CHARGING;
                }
            } catch (Throwable ignored) {}

            if (percent >= 0) batteryLevel = percent;
            logBattery("platform", percent);
            state.charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL
                    || plugged != 0;
            state.low = batteryLevel >= 0 && batteryLevel <= 15;
            TrioState.sChargingAttached = state.charging;
        }

        /**
         * Reads the colour SystemUI is currently painting its own status icons in.
         *
         * <p>{@code StatusBarIconView.mIconColor} is that answer at any instant,
         * which is what the glyph needs: the {@code onDarkChanged} hook only fires
         * on a change, so a bar that never changes colour before the first draw
         * would otherwise paint the glyph in the fallback colour (white), which is
         * invisible on a light status bar.
         *
         * <p>Read through the icon container so the value tracks the row the glyph
         * sits in. Any failure leaves the adapter ink as it was.
         */
        void sampleIconColour() {
            try {
                View icons = row.findViewById(resId(row, "statusIcons"));
                if (!(icons instanceof ViewGroup)) return;
                ViewGroup group = (ViewGroup) icons;
                for (int i = 0; i < group.getChildCount(); i++) {
                    View child = group.getChildAt(i);
                    int c = 0;
                    // StatusBarIconView keeps the colour in mIconColor ...
                    Object colour = Refl.get(iconColourField(child.getClass()), child);
                    if (colour instanceof Number) c = ((Number) colour).intValue();
                    if (c == 0) {
                        // ... while the modern Wi-Fi / mobile views keep it in their
                        // binding, which is where onIconTintChanged lands.
                        Object binding = Refl.get(BINDING_FIELD(child.getClass()), child);
                        if (binding != null) {
                            Object v = Refl.get(TINT_FIELD(binding.getClass()), binding);
                            if (v instanceof Number) c = ((Number) v).intValue();
                        }
                    }
                    if (c != 0) {
                        ink = c;
                        TrioState.ADAPTER_INK.put(glyphView, c);
                        return;
                    }
                }
            } catch (Throwable ignored) {
                // keep the last colour
            }
        }

        /** The {@code binding} field of a modern status bar view, cached. */
        private static final Map<Class<?>, java.lang.reflect.Field> BINDING_FIELD = new HashMap<>();
        /** The tint field inside a binding, cached. */
        private static final Map<Class<?>, java.lang.reflect.Field> TINT_FIELD = new HashMap<>();

        static java.lang.reflect.Field BINDING_FIELD(Class<?> type) {
            synchronized (BINDING_FIELD) {
                if (!BINDING_FIELD.containsKey(type)) {
                    BINDING_FIELD.put(type, Refl.field(type, "binding"));
                }
                return BINDING_FIELD.get(type);
            }
        }

        static java.lang.reflect.Field TINT_FIELD(Class<?> type) {
            synchronized (TINT_FIELD) {
                if (!TINT_FIELD.containsKey(type)) {
                    java.lang.reflect.Field f = null;
                    for (String name : new String[] {"iconColor", "tint", "mIconColor", "decorColor"}) {
                        f = Refl.field(type, name);
                        if (f != null) break;
                    }
                    TINT_FIELD.put(type, f);
                }
                return TINT_FIELD.get(type);
            }
        }

        private void publishState() {
            // TrioState.refresh() copies the statics into instance fields and
            // keeps the battery fields we set (MIUI fields are absent here).
            final int before = batteryLevel;
            state.level = batteryLevel;
            final int assigned = state.level;
            state.refresh();
            if (TrioConfig.debugLog() && state.level != assigned) {
                Object f = Refl.field(state.host.getClass(), "mLevel");
                TrioHooks.log(TrioHooks.LOG_WARN, "PixelOS battery refresh overwrote level: set="
                        + assigned + " after=" + state.level + " sampled=" + before
                        + " hostClass=" + state.host.getClass().getName()
                        + " mLevelField=" + f);
            }
            // The renderer must draw what was sampled, not what refresh() found on
            // a view that has no battery fields at all.
            state.level = batteryLevel;
            state.wifiLevel = TrioState.sWifiLevel;
            state.wifiPresent = TrioState.sWifiPresent;
            state.mobileLevel = TrioState.sMobileLevel;
            state.wifiStandard = TrioState.sWifiPresent ? TrioState.sWifiStandard : "";
            state.mobileType = TrioState.sMobileType;
            if (TrioConfig.debugLog()) {
                final long now = android.os.SystemClock.elapsedRealtime();
                if (now >= nextStateLog) {
                    nextStateLog = now + 2000L;
                    TrioHooks.log(TrioHooks.LOG_INFO, "PixelOS battery state: sampled=" + batteryLevel
                            + " published=" + state.level + " charging=" + state.charging);
                }
            }
        }

        private void logBattery(String source, int percent) {
            if (!TrioConfig.debugLog() || percent == lastLoggedLevel) return;
            lastLoggedLevel = percent;
            TrioHooks.log(TrioHooks.LOG_INFO, "PixelOS battery: source=" + source
                    + " percent=" + percent + " accepted=" + batteryLevel);
        }

        /** The pack's design capacity in microamp-hours, or 0 when unknown. */
        private static long batteryDesignMicroAmpHours(Context ctx) {
            try {
                Object service = ctx.getSystemService("batterymanager");
                Object v = Refl.callByName(service, "getChargeCounterDesign");
                if (v instanceof Number) return ((Number) v).longValue();
            } catch (Throwable ignored) {}
            return 0L;
        }

        private void sampleSlots(Context ctx) {
            SubscriptionManager subs = (SubscriptionManager) ctx.getSystemService(
                    Context.TELEPHONY_SUBSCRIPTION_SERVICE);
            TelephonyManager tel = (TelephonyManager) ctx.getSystemService(
                    Context.TELEPHONY_SERVICE);
            if (subs == null || tel == null) return;
            int[] levels = {-1, -1};
            int dataSlot = -1;
            try {
                int dataSubId = SubscriptionManager.getDefaultDataSubscriptionId();
                List<SubscriptionInfo> infos = subs.getActiveSubscriptionInfoList();
                if (infos != null) {
                    for (SubscriptionInfo info : infos) {
                        if (info == null) continue;
                        int subId = info.getSubscriptionId();
                        int slot = info.getSimSlotIndex();
                        if (subId == dataSubId) dataSlot = slot;
                        if (slot < 0 || slot >= 2) continue;
                        TelephonyManager per = tel.createForSubscriptionId(subId);
                        if (per == null) continue;
                        SignalStrength ss = per.getSignalStrength();
                        if (ss != null) {
                            int lv = ss.getLevel();
                            if (lv >= 0 && lv <= 4) levels[slot] = lv;
                        }
                    }
                }
            } catch (Throwable ignored) {}
            TrioState.sSlotLevels = levels;
            TrioState.sDataSlot = dataSlot;
            TrioState.sMobileLevel = dataSlot >= 0
                    ? levels[dataSlot] : Math.max(levels[0], levels[1]);
            // The network type label. PixelOS has no text model to read (that is a
            // ColorOS artefact), so it is derived from telephony directly, through
            // the same numeric mapping the ColorOS path uses.
            TrioState.sMobileType = networkTypeLabel(tel, ctx);
        }

        /**
         * The RAT the data connection is on, as the status bar would print it.
         *
         * <p>Read on the default-data subscription: the label describes the data
         * link, not voice. {@code getDataNetworkType} needs READ_PHONE_STATE, which
         * this process holds as {@code android.uid.systemui}; any refusal leaves the
         * label empty rather than guessing.
         */
        private static String networkTypeLabel(TelephonyManager tel, Context ctx) {
            try {
                TelephonyManager data = tel;
                int subId = SubscriptionManager.getDefaultDataSubscriptionId();
                if (subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                    TelephonyManager per = tel.createForSubscriptionId(subId);
                    if (per != null) data = per;
                }
                int display = 0;
                int override = 0;
                int voice = 0;
                Object o = Refl.callByName(data, "getDataNetworkType");
                if (o instanceof Integer) display = (Integer) o;
                try {
                    Object ov = Refl.callByName(data, "getNetworkTypeInService");
                    if (ov instanceof Integer) override = (Integer) ov;
                } catch (Throwable ignored) {}
                try {
                    Object v = Refl.callByName(data, "getVoiceNetworkType");
                    if (v instanceof Integer) voice = (Integer) v;
                } catch (Throwable ignored) {}
                return ColorOsPolicy.radioType(display, override, display, voice);
            } catch (Throwable ignored) {
                return "";
            }
        }

        private static String wifiStandard(WifiInfo info) {
            try {
                return WifiStandard.label(info.getWifiStandard(), info.getFrequency());
            } catch (Throwable ignored) {}
            return "";
        }

        void hideNative() {
            // Wi-Fi and mobile combo views, plus whatever view carries the battery,
            // by resource id when the ROM sets one ...
            hideById("wifi_combo");
            hideById("mobile_combo");
            hideById("battery_meter_composable_view");
            hideById("battery_meter_view");
            hideById("batteryRemainingIcon");
            // ... and by class / shape, because a Compose battery or a stacked
            // mobile view may not carry an id inside this row.
            View container = row.findViewById(resId(row, "statusIcons"));
            if (container instanceof ViewGroup) hideIn((ViewGroup) container);
            if (row instanceof ViewGroup) hideIn((ViewGroup) row);
            hideBattery();
        }

        /**
         * Hides the system's battery indicator wherever it sits in this row.
         *
         * <p>A dedicated pass rather than another entry in the icon name list: the
         * Android 17 status bar battery is a Compose capsule whose view carries no
         * battery-shaped class name, so a name list cannot see it. This looks for
         * battery by class name, by resource id name, and by being the trailing
         * unlabelled Compose child of the row - the slot the capsule occupies.
         */
        /**
         * Hides the system's battery indicator anywhere on this surface.
         *
         * <p>Scanned from the bar rather than from the icon row: the keyguard keeps
         * its battery in {@code status_icon_area}, beside the row rather than inside
         * it, which is why a row-scoped sweep let the capsule reappear when the
         * keyguard re-evaluated its visibility after a charger was connected.
         */
        void hideBattery() {
            View start = bar != null ? bar : row;
            if (!(start instanceof ViewGroup)) return;
            hideBatteryIn((ViewGroup) start, 0);
        }

        private void hideBatteryIn(ViewGroup group, int depth) {
            if (depth > 6) return;
            for (int i = group.getChildCount() - 1; i >= 0; i--) {
                View child = group.getChildAt(i);
                if (child == glyphView) continue;
                if (isBatteryIndicator(child)) {
                    hide(child);
                    continue;
                }
                if (child instanceof ViewGroup) hideBatteryIn((ViewGroup) child, depth + 1);
            }
        }

        /**
         * Hides the native status icons inside {@code group}.
         *
         * <p>Stops at the first matching view: the composite Wi-Fi / mobile views
         * have their own children, and hiding those individually would leave the
         * composite's layout pass with views it does not expect. Descent only
         * continues through plain containers (the row itself, the icon container).
         */
        void hideIn(ViewGroup group) {
            for (int i = group.getChildCount() - 1; i >= 0; i--) {
                View child = group.getChildAt(i);
                if (child == glyphView) continue;
                if (isNativeStatusIcon(child)) {
                    hide(child);
                } else if (isContainer(child)) {
                    hideIn((ViewGroup) child);
                }
            }
        }

        /** Only plain layout containers are walked; composite icon views are not. */
        boolean isContainer(View v) {
            final String name = v.getClass().getName();
            return name.equals("android.widget.LinearLayout")
                    || name.equals("android.widget.FrameLayout")
                    || name.equals("android.widget.RelativeLayout")
                    || name.endsWith("AlphaOptimizedLinearLayout")
                    || name.endsWith("AlphaOptimizedFrameLayout")
                    || name.endsWith("StatusIconContainer");
        }

        boolean isNativeStatusIcon(View v) {
            final String name = v.getClass().getName();
            return isComposeView(v)
                    || name.contains("ModernStatusBarWifiView")
                    || name.contains("ModernStatusBarMobileView")
                    || name.contains("BatteryMeterView")
                    || name.contains("StatusBarBattery")
                    || name.contains("BatteryMeter");
        }

        /**
         * Whether a view is the system's battery indicator, in any of its shapes.
         *
         * <p>Separate from {@link #isNativeStatusIcon} on purpose: the battery is the
         * one icon that must be hidden on surfaces where the glyph itself is not
         * drawn, so it is matched by intent rather than folded into the broader
         * "do not show the native icon" list.
         *
         * <p>Android 17 draws the status bar battery as a Compose capsule bound by
         * {@code UnifiedBatteryViewBinder}; its view is a bare {@code ComposeView}
         * with no battery-ish class name, which is why a name list alone missed it.
         */
        boolean isBatteryIndicator(View v) {
            if (v == null || v == glyphView) return false;
            final String name = v.getClass().getName();
            if (name.contains("Battery") || name.contains("battery")) return true;
            final int id = v.getId();
            if (id != View.NO_ID) {
                try {
                    String entry = v.getResources().getResourceEntryName(id);
                    if (entry != null && entry.toLowerCase().contains("battery")) return true;
                } catch (Throwable ignored) {}
            }
            return false;
        }

        void hideById(String name) {
            int id = resId(row, name);
            if (id == 0) return;
            View v = row.findViewById(id);
            if (v != null && v != glyphView) hide(v);
        }

        void hide(View v) {
            if (nativeHidden.add(v)) {
                nativeVisibility.put(v, v.getVisibility());
            }
            synchronized (HIDDEN) { HIDDEN.add(v); }
            if (v.getVisibility() != View.GONE) v.setVisibility(View.GONE);
        }

        void restore() {
            active = false;
            // Clear the hidden set before handing views back: the setVisibility
            // hook must not force GONE on the restoration writes below.
            List<View> hidden = new ArrayList<>(nativeHidden);
            Map<View, Integer> restoreVisibility = new IdentityHashMap<>(nativeVisibility);
            nativeHidden.clear();
            nativeVisibility.clear();
            synchronized (HIDDEN) { HIDDEN.removeAll(hidden); }
            if (glyphView != null) glyphView.setVisibility(View.GONE);
            for (View v : hidden) {
                Integer original = restoreVisibility.get(v);
                if (original != null) v.setVisibility(original);
            }
        }

        static boolean isComposeView(View v) {
            for (Class<?> c = v.getClass(); c != null; c = c.getSuperclass()) {
                if (c.getName().equals("androidx.compose.ui.platform.AbstractComposeView")
                        || c.getName().equals("androidx.compose.ui.platform.ComposeView")) return true;
            }
            return false;
        }

        void updateGlyphSize() {
            // Match the stock status icon height; width scales with the ring aspect.
            // Only resize between layout passes: calling setLayoutParams from inside
            // a measure/layout pass schedules another layout, which is how a status
            // bar turns into a relayout loop.
            int height = Math.max(dp(18), row.getHeight());
            int width = Math.round(height * 1.2f);
            ViewGroup.LayoutParams p = glyphView.getLayoutParams();
            if (p == null || (p.width == width && p.height == height)) return;
            if (((View) row).isInLayout()) return;
            ViewGroup.LayoutParams lp = glyphView.getLayoutParams();
            if (lp == null) {
                glyphView.setLayoutParams(new ViewGroup.LayoutParams(width, height));
            } else {
                lp.width = width;
                lp.height = height;
                glyphView.setLayoutParams(lp);
            }
        }

        void fail(Throwable error) {
            failed = true;
            try { restore(); } catch (Throwable ignored) {}
            TrioHooks.log(TrioHooks.LOG_WARN, "PixelOS host failed: " + error);
        }

        @Override public void onViewAttachedToWindow(View v) { invalidateHosts(); }
        @Override public void onViewDetachedFromWindow(View v) { restore(); }
    }

    // ================================================================ glyph

    private static final class Glyph extends Drawable {
        final Host host;
        final Paint layerPaint = new Paint();
        private long nextDrawLog;
        private String lastDrawNote;

        /**
         * Traces what the frame is actually built from: the state values as they
         * reach the renderer, not as they were sampled. Shares the "PixelOS battery"
         * prefix with the sampling log so one filter shows the whole chain.
         */
        private void logDraw(int w, int h) {
            if (!TrioConfig.debugLog()) return;
            final long now = android.os.SystemClock.elapsedRealtime();
            if (now < nextDrawLog) return;
            nextDrawLog = now + 2000L;
            String note = "PixelOS battery draw: level=" + host.state.level
                    + " charging=" + host.state.charging
                    + " wifi=" + host.state.wifiLevel + "/" + host.state.wifiPresent
                    + " mob=" + host.state.mobileLevel + " fg=" + Integer.toHexString(host.state.foreground())
                    + " size=" + w + "x" + h;
            if (!note.equals(lastDrawNote)) {
                lastDrawNote = note;
                TrioHooks.log(TrioHooks.LOG_INFO, note);
            }
        }
        Glyph(Host host) { this.host = host; }

        @Override public void draw(Canvas canvas) {
            if (!host.active || host.failed || getBounds().isEmpty()) return;
            host.sample();
            int save = canvas.save();
            try {
                canvas.saveLayer(getBounds().left, getBounds().top,
                        getBounds().right, getBounds().bottom, layerPaint);
                canvas.translate(getBounds().left, getBounds().top);
                canvas.clipRect(0, 0, getBounds().width(), getBounds().height());
                logDraw(getBounds().width(), getBounds().height());
                TrioSettings cfg = TrioConfig.get();
                TrioRenderer.drawState(canvas, getBounds().width(), getBounds().height(),
                        host.state, cfg);
                // The charge flow is a time-based sweep: it needs a frame every vsync
                // while it runs, or it freezes at whatever phase the last state
                // change left it on.
                if (TrioRenderer.chargeFlowActive(cfg, host.state.level, host.state.charging,
                        host.state.chargingPaused)
                        && host.glyphView.isShown()
                        && host.row.getWindowVisibility() == View.VISIBLE) {
                    host.glyphView.postInvalidateOnAnimation();
                }
            } catch (Throwable error) {
                host.failed = true;
                MAIN.post(() -> host.fail(error));
            } finally { canvas.restoreToCount(save); }
        }
        @Override public int getIntrinsicWidth() { return 24; }
        @Override public int getIntrinsicHeight() { return 20; }
        @Override public void setAlpha(int alpha) { layerPaint.setAlpha(alpha); invalidateSelf(); }
        @Override public void setColorFilter(ColorFilter filter) {
            layerPaint.setColorFilter(filter); invalidateSelf();
        }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
