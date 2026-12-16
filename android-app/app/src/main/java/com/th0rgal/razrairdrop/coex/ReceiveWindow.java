// SPDX-License-Identifier: GPL-3.0-or-later
package com.th0rgal.razrairdrop.coex;

import android.app.Service;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.security.SecureRandom;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * Ties HyperOS AirDrop receiving to Xiaomi Share's "Everyone for 10 min" switch
 * (Settings.System mishare_switch_status == 2) and renews AirDropConfig serviceId
 * on screen-on so macOS rediscovers cleanly.
 */
final class ReceiveWindow {
    static final String SWITCH = "mishare_switch_status";
    static final int SWITCH_EVERYONE = 2;

    private static final String FORCE_START = "com.miui.mishare.action.AIRDROP_FORCE_START_RECEIVE";
    private static final String FORCE_STOP = "com.miui.mishare.action.AIRDROP_FORCE_STOP_RECEIVE";
    private static final String MISHARE_SERVICE = "com.miui.mishare.connectivity.MiShareService";
    private static final String AIRDROP_SERVICE = "com.xiaomi.sharop.service.AirDropService";
    private static final String AIRDROP_CONFIG = "com.xiaomi.sharop.model.AirDropConfig";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final SecureRandom random = new SecureRandom();
    private Service miShare;
    private Service airDrop;
    private ContentObserver observer;
    private boolean receiving;
    private Method stopSession;
    private Method sendingDiscovery;
    private Field configField;
    private Method setServiceId;

    void install(XposedModule module, String apkPath, ClassLoader loader) throws Exception {
        Class<?> miShareClass = loader.loadClass(MISHARE_SERVICE);
        Class<?> airDropClass = loader.loadClass(AIRDROP_SERVICE);
        stopSession = airDropClass.getMethod("stopSharopSession", boolean.class);
        sendingDiscovery = airDropClass.getMethod("isSendingDiscoveryRunning");

        module.hook(miShareClass.getDeclaredMethod("onCreate"))
                .setId("receive_mishare_create")
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    attach((Service) chain.getThisObject());
                    return result;
                });
        module.hook(miShareClass.getDeclaredMethod("onDestroy"))
                .setId("receive_mishare_destroy")
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    if (miShare == chain.getThisObject()) detach();
                    return chain.proceed();
                });
        module.hook(airDropClass.getDeclaredMethod("onCreate"))
                .setId("receive_airdrop_create")
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    airDrop = (Service) chain.getThisObject();
                    return result;
                });
        module.hook(airDropClass.getDeclaredMethod("onDestroy"))
                .setId("receive_airdrop_destroy")
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    if (airDrop == chain.getThisObject()) airDrop = null;
                    return chain.proceed();
                });

        Method[] wake = AwdlWakeResolver.resolve(apkPath, loader);
        Method bleSeen = wake[1];
        module.hook(wake[0])
                .setId("receive_screen_on")
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object service = chain.getThisObject();
                    if (receiving) renewServiceId(service);
                    Object result = chain.proceed();
                    handler.post(() -> {
                        if (!receiving) return;
                        try {
                            bleSeen.invoke(service, (Object) new byte[0]);
                        } catch (ReflectiveOperationException error) {
                            Log.e(CoexModule.TAG, "AWDL start on screen on failed", error);
                        }
                    });
                    return result;
                });
        Log.i(CoexModule.TAG, "installed receive switch hooks=" + wake[0] + ", " + wake[1]);
    }

    private void renewServiceId(Object service) {
        try {
            if (configField == null) {
                for (Field field : service.getClass().getDeclaredFields()) {
                    if (field.getType().getName().equals(AIRDROP_CONFIG)) {
                        field.setAccessible(true);
                        configField = field;
                        setServiceId = field.getType().getMethod("setServiceId", String.class);
                        break;
                    }
                }
            }
            Object config = configField != null ? configField.get(service) : null;
            if (config == null) return;
            byte[] bytes = new byte[6];
            random.nextBytes(bytes);
            StringBuilder id = new StringBuilder();
            for (byte b : bytes) id.append(String.format("%02x", b));
            setServiceId.invoke(config, id.toString());
        } catch (ReflectiveOperationException error) {
            Log.e(CoexModule.TAG, "renew AirDrop service id failed", error);
        }
    }

    private void attach(Service service) {
        detach();
        miShare = service;
        receiving = false;
        observer = new ContentObserver(handler) {
            @Override
            public void onChange(boolean selfChange) {
                apply();
            }
        };
        service.getContentResolver().registerContentObserver(
                Settings.System.getUriFor(SWITCH), false, observer);
        apply();
    }

    private void detach() {
        if (observer != null && miShare != null) {
            miShare.getContentResolver().unregisterContentObserver(observer);
        }
        observer = null;
        miShare = null;
        receiving = false;
    }

    private void apply() {
        if (miShare == null) return;
        boolean everyone = everyone(miShare);
        if (everyone == receiving) return;
        receiving = everyone;
        try {
            if (!everyone && airDrop != null) {
                stopSession.invoke(airDrop, (boolean) sendingDiscovery.invoke(airDrop));
            }
        } catch (ReflectiveOperationException error) {
            Log.e(CoexModule.TAG, "stop receive session failed", error);
        }
        miShare.onStartCommand(new Intent(everyone ? FORCE_START : FORCE_STOP), 0, 0);
        Log.i(CoexModule.TAG, "AirDrop receiving " + (everyone ? "on (everyone)" : "off"));
    }

    static boolean everyone(Context context) {
        ContentResolver resolver = context.getContentResolver();
        return Settings.System.getInt(resolver, SWITCH, 0) == SWITCH_EVERYONE;
    }
}
