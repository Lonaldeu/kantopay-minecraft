package dev.lonaldeo.kantopay;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** What PUT /server/floodgate says. The API reads a missing prefix and a blank one differently. */
class CrossplayTest {

    @Test
    void floodgateReportForwarded() {
        assertEquals("{\"installed\":true,\"prefix\":\".\"}", Crossplay.floodgateReport(true, "."));
        // username-prefix: "" renames nobody. Sent blank, so the store puts no "." on a name.
        assertEquals("{\"installed\":true,\"prefix\":\"\"}", Crossplay.floodgateReport(true, ""));
        // Floodgate would not say: no prefix field, which the API reads as the default ".".
        assertEquals("{\"installed\":true}", Crossplay.floodgateReport(true, null));
        assertEquals("{\"installed\":false}", Crossplay.floodgateReport(false, "."));
    }
}
