package com.stastyle.gptwatchbridge;

import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/** Picks the headset to use among the HFP-connected devices. Pure Java for unit tests. */
public final class DeviceChooser {

    private DeviceChooser() {}

    /**
     * The device whose name contains "watch" (case-insensitive), else the first one;
     * null when the list is null or empty.
     */
    public static <T> T pick(List<T> devices, Function<T, String> nameOf) {
        if (devices == null || devices.isEmpty()) return null;
        for (T d : devices) {
            String n = nameOf.apply(d);
            if (n != null && n.toLowerCase(Locale.ROOT).contains("watch")) return d;
        }
        return devices.get(0);
    }

    /** The device with this address (compared case-insensitively), or null. */
    public static <T> T byAddress(List<T> devices, Function<T, String> addressOf, String address) {
        if (devices == null || address == null) return null;
        for (T d : devices) {
            String a = addressOf.apply(d);
            if (a != null && a.equalsIgnoreCase(address)) return d;
        }
        return null;
    }
}
