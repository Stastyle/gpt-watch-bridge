package com.stastyle.gptwatchbridge;

import static org.junit.Assert.assertEquals;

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
}
