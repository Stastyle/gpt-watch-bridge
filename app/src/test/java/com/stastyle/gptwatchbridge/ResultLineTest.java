package com.stastyle.gptwatchbridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ResultLineTest {

    @Test
    public void formatsPlainValuesWithoutQuotes() {
        String line = ResultLine.of("start", true)
                .put("method", "voice_recognition")
                .put("device", "24:24:B7:E9:DD:81")
                .put("elapsed_ms", 812)
                .toString();
        assertEquals("RESULT action=start ok=true method=voice_recognition device=24:24:B7:E9:DD:81 elapsed_ms=812", line);
    }

    @Test
    public void quotesValuesWithSpacesAndSkipsNulls() {
        String line = ResultLine.of("start", false)
                .put("name", "Galaxy Watch Ultra (4GYR)")
                .put("missing", null)
                .put("reason", "say \"hi\"")
                .toString();
        assertEquals("RESULT action=start ok=false name=\"Galaxy Watch Ultra (4GYR)\" reason=\"say \\\"hi\\\"\"", line);
    }

    @Test
    public void emptyValueIsQuoted() {
        assertEquals("RESULT action=status ok=true name=\"\"", ResultLine.of("status", true).put("name", "").toString());
    }

    @Test
    public void parsesItsOwnOutputIncludingQuotedValues() {
        String line = ResultLine.of("start", true)
                .put("method", "connect_audio")
                .put("name", "Galaxy Watch Ultra (4GYR)")
                .put("steps", "set_active:true,virtual_call:true")
                .put("reason", "say \"hi\"")
                .toString();
        ResultLine r = ResultLine.parse(line);
        assertTrue(r.ok());
        assertEquals("start", r.action());
        assertEquals("connect_audio", r.get("method"));
        assertEquals("Galaxy Watch Ultra (4GYR)", r.get("name"));
        assertEquals("set_active:true,virtual_call:true", r.get("steps"));
        assertEquals("say \"hi\"", r.get("reason"));
        assertEquals(line, r.toString());
    }

    @Test
    public void parseOfGarbageIsNotOk() {
        ResultLine r = ResultLine.parse("Exception in thread main");
        assertFalse(r.ok());
        assertEquals("unparsable", r.get("reason"));
        assertFalse(ResultLine.parse(null).ok());
    }
}
