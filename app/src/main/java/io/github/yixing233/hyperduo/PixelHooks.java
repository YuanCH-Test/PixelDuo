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

import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.util.ArrayList;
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
            if (call.receiver instanceof View && isHiddenByHost((View) call.receiver)
                    && call.args.length == 1 && call.args[0] instanceof Integer
                    && (Integer) call.args[0] != View.GONE) {
                call.args[0] = View.GONE;
            }
        }, null);
        TrioHooks.log(TrioHooks.LOG_INFO,
                "PixelOS adapter installed, hooks=" + count + " phoneBar=" + phoneBarClass.getName());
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
        View row = bar.findViewById(resId(bar, "system_icons"));
        if (row == null) return;
        Host host = host(row);
        host.bar = bar;
        host.capture();
        host.apply();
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

    private static int resId(View view, String name) {
        if (view == null) return 0;
        try {
            return view.getResources().getIdentifier(name, "id", "com.android.systemui");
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

    private static boolean isHiddenByHost(View v) {
        for (Host host : hosts()) {
            if (host.nativeHidden.contains(v)) return true;
        }
        return false;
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
            View container = row.findViewById(resId(row, "statusIcons"));
            ViewGroup parent = container instanceof ViewGroup ? (ViewGroup) container
                    : row instanceof ViewGroup ? (ViewGroup) row : null;
            if (parent == null) return;
            // The glyph sits with the status icons (the battery slot is the first
            // one in the row), ahead of whatever Wi-Fi / mobile views are there.
            parent.addView(glyphView, 0, new LinearLayout.LayoutParams(dp(24), dp(20)));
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
            publishState();
        }

        private void sampleNow() {
            final Context ctx = context;
            if (ctx == null) return;
            try {
                Intent battery = ctx.registerReceiver(null,
                        new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                if (battery != null) {
                    int level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                    int scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                    int status = battery.getIntExtra(BatteryManager.EXTRA_STATUS,
                            BatteryManager.BATTERY_STATUS_UNKNOWN);
                    int plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
                    if (level >= 0 && scale > 0) {
                        batteryLevel = Math.round(level * 100f / scale);
                    }
                    state.charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                            || plugged != 0;
                    state.low = batteryLevel >= 0 && batteryLevel <= 15;
                    TrioState.sChargingAttached = state.charging;
                }
            } catch (Throwable ignored) {}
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

        private void publishState() {
            // TrioState.refresh() copies the statics into instance fields and
            // keeps the battery fields we set (MIUI fields are absent here).
            state.level = batteryLevel;
            state.refresh();
            state.wifiLevel = TrioState.sWifiLevel;
            state.wifiPresent = TrioState.sWifiPresent;
            state.mobileLevel = TrioState.sMobileLevel;
            state.wifiStandard = TrioState.sWifiPresent ? TrioState.sWifiStandard : "";
            state.mobileType = TrioState.sMobileType;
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
            // ... and by class / shape, because a Compose battery or a stacked
            // mobile view may not carry an id inside this row.
            View container = row.findViewById(resId(row, "statusIcons"));
            if (container instanceof ViewGroup) hideIn((ViewGroup) container);
            if (row instanceof ViewGroup) hideIn((ViewGroup) row);
        }

        void hideIn(ViewGroup group) {
            for (int i = group.getChildCount() - 1; i >= 0; i--) {
                View child = group.getChildAt(i);
                if (child == glyphView) continue;
                if (isNativeStatusIcon(child)) {
                    hide(child);
                } else if (child instanceof ViewGroup) {
                    hideIn((ViewGroup) child);
                }
            }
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
            ViewGroup.LayoutParams p = glyphView.getLayoutParams();
            int height = Math.max(dp(18), row.getHeight());
            int width = Math.round(height * 1.2f);
            if (p.width != width || p.height != height) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(width, height);
                lp.gravity = Gravity.CENTER_VERTICAL;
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
                TrioRenderer.drawState(canvas, getBounds().width(), getBounds().height(),
                        host.state, TrioConfig.get());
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
