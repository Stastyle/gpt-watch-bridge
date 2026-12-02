package com.stastyle.gptwatchbridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

public class DeviceChooserTest {

    private static final class Dev {
        final String address, name;
        Dev(String address, String name) { this.address = address; this.name = name; }
    }

    private final Dev buds = new Dev("11:11:11:11:11:11", "Galaxy Buds3 Pro");
    private final Dev watch = new Dev("24:24:B7:E9:DD:81", "Galaxy Watch Ultra (4GYR)");
    private final Dev car = new Dev("22:22:22:22:22:22", null);

    @Test
    public void prefersADeviceNamedWatch() {
        List<Dev> devices = Arrays.asList(buds, car, watch);
        assertEquals(watch, DeviceChooser.pick(devices, d -> d.name));
    }

    @Test
    public void fallsBackToTheFirstDevice() {
        assertEquals(buds, DeviceChooser.pick(Arrays.asList(buds, car), d -> d.name));
    }

    @Test
    public void emptyListGivesNull() {
        assertNull(DeviceChooser.pick(Collections.<Dev>emptyList(), d -> d.name));
        assertNull(DeviceChooser.pick((List<Dev>) null, d -> d.name));
    }

    @Test
    public void findsByAddressIgnoringCase() {
        List<Dev> devices = Arrays.asList(buds, watch);
        assertEquals(watch, DeviceChooser.byAddress(devices, d -> d.address, "24:24:b7:e9:dd:81"));
        assertNull(DeviceChooser.byAddress(devices, d -> d.address, "33:33:33:33:33:33"));
        assertNull(DeviceChooser.byAddress(devices, d -> d.address, null));
    }
}
