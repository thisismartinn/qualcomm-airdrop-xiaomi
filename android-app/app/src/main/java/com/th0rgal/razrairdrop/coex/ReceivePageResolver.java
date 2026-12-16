// SPDX-License-Identifier: GPL-3.0-or-later
package com.th0rgal.razrairdrop.coex;

import java.lang.reflect.Method;

import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.matchers.MethodMatcher;

/**
 * Resolves MiShareAirDropSettingActivity's session start/stop methods by action strings.
 */
final class ReceivePageResolver {
    static final String PAGE = "com.miui.mishare.activity.MiShareAirDropSettingActivity";
    private static final String START = "com.miui.mishare.action.AIRDROP_FORCE_START_RECEIVE";
    private static final String STOP_SESSION = "com.xiaomi.sharop.STOP_SESSION";

    static Method[] resolve(String apkPath, ClassLoader loader) throws Exception {
        try (DexKitBridge bridge = StaInfoResolver.open(apkPath)) {
            Method[] result = new Method[2];
            String[] strings = {START, STOP_SESSION};
            for (int i = 0; i < 2; i++) {
                result[i] = StaInfoResolver.unique(bridge.findMethod(FindMethod.create()
                        .searchPackages("com.miui.mishare.activity")
                        .matcher(MethodMatcher.create().declaredClass(PAGE).usingStrings(strings[i])
                                .paramCount(0).returnType("void"))), strings[i])
                        .getMethodInstance(loader);
                result[i].setAccessible(true);
            }
            return result;
        }
    }

    private ReceivePageResolver() {}
}
