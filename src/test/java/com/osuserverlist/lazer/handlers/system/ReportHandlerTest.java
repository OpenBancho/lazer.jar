package com.osuserverlist.lazer.handlers.system;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ReportHandlerTest {

    @Test
    void staffReadTheReasonTheCommentAndWhatWasSaid() {
        assertEquals("Insults — he keeps going (message: \"you suck\")", ReportHandler.describe("Insults", " he keeps going ", "message", "you suck"));
        assertEquals("Cheating", ReportHandler.describe("Cheating", "", "user", null));
        assertEquals("no reason given", ReportHandler.describe(null, null, "user", null));
    }

    @Test
    void aLongReportFitsTheLog() {
        assertTrue(ReportHandler.describe("Spam", "x".repeat(5000), "comment", "y".repeat(5000)).length() <= 512 + 340);
    }

    @Test
    void onlyRealPicturesAreScreenshots() {
        assertEquals("jpg", ScreenshotHandler.extension(new byte[] { (byte) 0xFF, (byte) 0xD8, 1, 2, (byte) 0xFF, (byte) 0xD9 }));
        assertEquals("png", ScreenshotHandler.extension(new byte[] { (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 26, '\n', 0 }));
        assertNull(ScreenshotHandler.extension("<html></html>".getBytes()));
        assertNull(ScreenshotHandler.extension(new byte[0]));
    }
}
