package com.fongmi.android.tv.utils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

public class LoginStateSyncPathTest {

    private static final String APP = "/data/data/com.fongmi.android.tv";
    private static final String APP_RAW = "/data/user/0/com.fongmi.android.tv";
    private static final String SDCARD = "/storage/emulated/0";
    private static final String SDCARD_RAW = "/mnt/sdcard";

    private static String norm(String path) {
        return LoginStateSync.normalize(path, APP, APP_RAW, SDCARD, SDCARD_RAW);
    }

    @Test
    public void virtualPrefixesPreserved() {
        assertEquals("sdcard/TV/cookie.txt", norm("sdcard/TV/cookie.txt"));
        assertEquals("app/shared_prefs/a.xml", norm("app/shared_prefs/a.xml"));
    }

    @Test
    public void appRootSpellingsMapToApp() {
        assertEquals("app/shared_prefs/a.xml", norm(APP + "/shared_prefs/a.xml"));
        assertEquals("app/shared_prefs/a.xml", norm(APP_RAW + "/shared_prefs/a.xml"));
    }

    @Test
    public void sdcardRootSpellingsMapToSdcard() {
        assertEquals("sdcard/TV/x", norm(SDCARD + "/TV/x"));
        assertEquals("sdcard/TV/x", norm(SDCARD_RAW + "/TV/x"));
    }

    @Test
    public void sdcardAliasesNoLongerCrossToApp() {
        assertEquals("sdcard/TV/x", norm("/sdcard/TV/x"));
        assertEquals("sdcard/TV/x", norm("/storage/self/primary/TV/x"));
        assertEquals("sdcard/TV/x", norm("/storage/emulated/0/TV/x"));
    }

    @Test
    public void schemeFormsMapToKeys() {
        assertEquals("app/shared_prefs/a.xml", norm("app:shared_prefs/a.xml"));
        assertEquals("sdcard/TV/x", norm("sdcard:TV/x"));
    }

    @Test
    public void fileSchemeStripped() {
        assertEquals("sdcard/TV/x", norm("file:///storage/emulated/0/TV/x"));
        assertEquals("app/shared_prefs/a.xml", norm("file://" + APP + "/shared_prefs/a.xml"));
    }

    @Test
    public void unknownAbsolutePathsAreRejected() {
        assertEquals("", norm("/etc/passwd"));
        assertEquals("", norm("/data/local/tmp/x"));
    }

    @Test
    public void siblingPackageDirIsNotMisRootedToApp() {
        assertEquals("", norm(APP + ".other/x"));
        assertEquals("", norm(APP_RAW + ".other/x"));
    }

    @Test
    public void traversalRejected() {
        assertEquals("", norm("sdcard/../app/secret"));
        assertEquals("", norm("app/../../etc/passwd"));
        assertEquals("", norm(".."));
    }

    @Test
    public void normalizeIsIdempotent() {
        List<String> inputs = Arrays.asList(
                "sdcard/TV/cookie.txt", "app/shared_prefs/a.xml",
                APP + "/shared_prefs/a.xml", APP_RAW + "/shared_prefs/a.xml",
                SDCARD + "/TV/x", SDCARD_RAW + "/TV/x",
                "/sdcard/TV/x", "/storage/self/primary/TV/x",
                "app:shared_prefs/a.xml", "sdcard:TV/x",
                "/etc/passwd", APP + ".other/x", "..");
        for (String input : inputs) {
            String once = norm(input);
            assertEquals("idempotent for " + input, once, norm(once));
        }
    }

    @Test
    public void bothTreesDoNotCollapse() {
        String appAbsolute = APP + "/shared_prefs/a.xml";
        String sdcardAbsolute = SDCARD + "/TV/c.txt";
        assertEquals("app/shared_prefs/a.xml", norm(appAbsolute));
        assertEquals("sdcard/TV/c.txt", norm(sdcardAbsolute));
        assertNotEquals(norm(appAbsolute), norm(sdcardAbsolute));
    }
}
