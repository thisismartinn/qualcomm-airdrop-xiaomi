// SPDX-License-Identifier: GPL-3.0-or-later
package com.th0rgal.razrairdrop.coex;

import java.lang.reflect.Method;

import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.matchers.MethodMatcher;

/**
 * Resolves AirDropAvailability.isWonderEnabled() (5.5.1: com.miui.mishare.connectivity.c.e())
 * by the "/proc/sys/net/wonder/wonder_enable" sysctl path string so native HyperOS Share Sheet
 * keeps AirDropShareTrampolineActivity enabled even across Wi-Fi toggles.
 */
final class WonderAvailabilityResolver {
    private static final String WONDER_SYSCTL = "/proc/sys/net/wonder/wonder_enable";

    static Method resolve(String apkPath, ClassLoader loader) throws Exception {
        try (DexKitBridge bridge = StaInfoResolver.open(apkPath)) {
            Method method = StaInfoResolver.unique(bridge.findMethod(FindMethod.create()
                    .searchPackages("com.miui.mishare.connectivity")
                    .matcher(MethodMatcher.create()
                            .usingStrings(WONDER_SYSCTL)
                            .returnType("boolean"))), "wonder availability")
                    .getMethodInstance(loader);
            method.setAccessible(true);
            return method;
        }
    }

    private WonderAvailabilityResolver() {}
}
