// SPDX-License-Identifier: GPL-3.0-or-later
// Adapted from wxxsfxyzm/MiAirDrop CoexModule for qualcomm-airdrop-xiaomi (nezha Phase 3C).
package com.th0rgal.razrairdrop.coex;

import android.net.wifi.WifiInfo;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * HyperOS Xiaomi Share AirDrop coexistence & Apple-style receiving module.
 *
 * - 5 GHz Wi-Fi coexistence: masks WifiConflictManager's STA snapshot 5 GHz
 *   frequency to 2412 MHz so Xiaomi Share never drops 5 GHz Wi-Fi while our
 *   Wondertap driver + owly TSF hopping runs MCC on wondertap0/xos0.
 * - Receiving: binds AirDrop receiving to Xiaomi Share's "Everyone for 10 min"
 *   visibility switch (Settings.System mishare_switch_status == 2) instead of
 *   requiring the settings receive page to stay open.
 */
public final class CoexModule extends XposedModule {
    static final String TAG = "AirDropCoex";
    private static final String PACKAGE = "com.miui.mishare.connectivity";
    private static final String UI_PROCESS = PACKAGE + ":ui";
    private static final int MASKED_FREQUENCY = 2412;

    private final AtomicBoolean installed = new AtomicBoolean();
    private volatile Field frequencyField;
    private volatile int lastMasked;
    private String processName;

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        processName = param.getProcessName();
    }

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        if (!PACKAGE.equals(param.getPackageName()) || !param.isFirstPackage()
                || !installed.compareAndSet(false, true)) {
            return;
        }
        if (PACKAGE.equals(processName)) {
            installStaHook(param);
            installWonderAvailabilityHook(param);
            try {
                new ReceiveWindow().install(this, param.getApplicationInfo().sourceDir,
                        param.getClassLoader());
            } catch (Throwable error) {
                Log.e(TAG, "receive window install failed", error);
            }
        } else if (UI_PROCESS.equals(processName)) {
            installWonderAvailabilityHook(param);
            try {
                new ReceivePage().install(this, param.getApplicationInfo().sourceDir,
                        param.getClassLoader());
            } catch (Throwable error) {
                Log.e(TAG, "receive page install failed; stock receive page stays", error);
            }
        }
    }

    private static final String XOS_SERVICE_NAME = "com.domestic.xoscomm.IDomesticXOsComm/default";
    private volatile Method checkServiceMethod;

    private Boolean isXosBridgePublished() {
        try {
            Method m = checkServiceMethod;
            if (m == null) {
                Class<?> sm = Class.forName("android.os.ServiceManager");
                m = sm.getMethod("checkService", String.class);
                m.setAccessible(true);
                checkServiceMethod = m;
            }
            return m.invoke(null, XOS_SERVICE_NAME) != null;
        } catch (Throwable error) {
            return null;
        }
    }

    private void installWonderAvailabilityHook(XposedModuleInterface.PackageReadyParam param) {
        try {
            Method isWonderEnabled = WonderAvailabilityResolver.resolve(
                    param.getApplicationInfo().sourceDir, param.getClassLoader());
            hook(isWonderEnabled)
                    .setId("wonder_availability")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Boolean published = isXosBridgePublished();
                        return published != null ? published : chain.proceed();
                    });
            Log.i(TAG, "installed wonder availability hook=" + isWonderEnabled);
        } catch (Throwable error) {
            Log.w(TAG, "wonder availability hook skipped (relying on kernel sysctl)", error);
        }
    }

    private void installStaHook(XposedModuleInterface.PackageReadyParam param) {
        try {
            Method factory = StaInfoResolver.resolve(param.getApplicationInfo().sourceDir,
                    param.getClassLoader());
            hook(factory)
                    .setId("sta_info_factory")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> mask(chain.proceed(), (WifiInfo) chain.getArg(0)));
            Log.i(TAG, "installed hook=" + factory);
        } catch (Throwable error) {
            Log.e(TAG, "STA hook install failed; Xiaomi Share keeps stock 5GHz handoff", error);
        }
    }

    private Object mask(Object snapshot, WifiInfo info) {
        if (snapshot == null || info == null) return snapshot;
        int frequency = info.getFrequency();
        if (frequency < 5000 || frequency >= 6000) return snapshot;
        try {
            Field field = frequencyField(snapshot, frequency, info.getNetworkId());
            if (field == null || field.getInt(snapshot) != frequency) return snapshot;
            field.setInt(snapshot, MASKED_FREQUENCY);
            if (lastMasked != frequency) {
                lastMasked = frequency;
                Log.i(TAG, "5GHz STA kept for AWDL (" + frequency + " MHz reported as "
                        + MASKED_FREQUENCY + ")");
            }
        } catch (Throwable error) {
            Log.e(TAG, "mask failed", error);
        }
        return snapshot;
    }

    private Field frequencyField(Object snapshot, int frequency, int networkId)
            throws IllegalAccessException {
        Field cached = frequencyField;
        if (cached != null) return cached;
        Field match = null;
        int count = 0;
        for (Field field : snapshot.getClass().getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) || field.getType() != int.class) continue;
            field.setAccessible(true);
            if (field.getInt(snapshot) == frequency && frequency != networkId) {
                match = field;
                count++;
            }
        }
        if (count != 1) {
            Log.w(TAG, "frequency field matches=" + count);
            return null;
        }
        frequencyField = match;
        return match;
    }
}
