package com.stastyle.gptwatchbridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

public class BridgeRequestTest {

    @Test
    public void parsesActionsCaseInsensitivelyWithAliases() {
        assertEquals(BridgeRequest.Action.START, BridgeRequest.parse("start", null, null).action);
        assertEquals(BridgeRequest.Action.START, BridgeRequest.parse(" START ", null, null).action);
        assertEquals(BridgeRequest.Action.START, BridgeRequest.parse("on", null, null).action);
        assertEquals(BridgeRequest.Action.STOP, BridgeRequest.parse("stop", null, null).action);
        assertEquals(BridgeRequest.Action.STOP, BridgeRequest.parse("Off", null, null).action);
        assertEquals(BridgeRequest.Action.STATUS, BridgeRequest.parse("status", null, null).action);
    }

    @Test
    public void missingActionMeansStatus() {
        assertEquals(BridgeRequest.Action.STATUS, BridgeRequest.parse(null, null, null).action);
        assertEquals(BridgeRequest.Action.STATUS, BridgeRequest.parse("  ", null, null).action);
    }

    @Test
    public void unknownActionIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> BridgeRequest.parse("dance", null, null));
    }

    @Test
    public void normalizesAddresses() {
        assertEquals("24:24:B7:E9:DD:81", BridgeRequest.normalizeAddress("24:24:b7:e9:dd:81"));
        assertEquals("24:24:B7:E9:DD:81", BridgeRequest.normalizeAddress("24-24-B7-E9-DD-81"));
        assertEquals("24:24:B7:E9:DD:81", BridgeRequest.normalizeAddress("2424b7e9dd81"));
        assertEquals("24:24:B7:E9:DD:81", BridgeRequest.normalizeAddress("  24:24:B7:E9:DD:81 "));
        assertNull(BridgeRequest.normalizeAddress(null));
        assertNull(BridgeRequest.normalizeAddress(""));
        assertNull(BridgeRequest.parse("start", "  ", null).address);
    }

    @Test
    public void rejectsMalformedAddresses() {
        assertThrows(IllegalArgumentException.class, () -> BridgeRequest.normalizeAddress("24:24:B7:E9:DD"));
        assertThrows(IllegalArgumentException.class, () -> BridgeRequest.normalizeAddress("ZZ:24:B7:E9:DD:81"));
        assertThrows(IllegalArgumentException.class, () -> BridgeRequest.parse("start", "watch", null));
    }

    @Test
    public void timeoutDefaultsAndClamps() {
        assertEquals(BridgeRequest.DEFAULT_TIMEOUT_MS, BridgeRequest.parse("start", null, null).timeoutMs);
        assertEquals(BridgeRequest.DEFAULT_TIMEOUT_MS, BridgeRequest.parse("start", null, "").timeoutMs);
        assertEquals(2500, BridgeRequest.parse("start", null, "2500").timeoutMs);
        assertEquals(BridgeRequest.MIN_TIMEOUT_MS, BridgeRequest.parse("start", null, "1").timeoutMs);
        assertEquals(BridgeRequest.MAX_TIMEOUT_MS, BridgeRequest.parse("start", null, "999999").timeoutMs);
        assertThrows(IllegalArgumentException.class, () -> BridgeRequest.parse("start", null, "soon"));
    }

    @Test
    public void actionNameIsLowerCase() {
        assertEquals("start", BridgeRequest.parse("START", null, null).actionName());
        assertEquals("status", BridgeRequest.parse(null, null, null).actionName());
    }

    @Test
    public void optionsDefaultAndParse() {
        BridgeRequest d = BridgeRequest.parse("start", null, null);
        assertEquals(BridgeRequest.COMM_MODE_TRACK, d.commMode);
        assertEquals(true, d.openChatgpt);
        BridgeRequest r = BridgeRequest.parse("start", null, null, "2", "false");
        assertEquals(2, r.commMode);
        assertEquals(false, r.openChatgpt);
        assertEquals(0, BridgeRequest.parse("start", null, null, "0", "TRUE").commMode);
        assertThrows(IllegalArgumentException.class, () -> BridgeRequest.parse("start", null, null, "3", null));
        assertThrows(IllegalArgumentException.class, () -> BridgeRequest.parse("start", null, null, null, "maybe"));
    }
}
