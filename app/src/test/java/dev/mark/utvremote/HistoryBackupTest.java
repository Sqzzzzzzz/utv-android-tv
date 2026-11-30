package dev.mark.utvremote;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.HashSet;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public final class HistoryBackupTest {
    private static final String ONE = "https://www.u-tv.ru/shows/mama-v-16/episodes/1900566/";
    private static final String OTHER = "https://www.u-tv.ru/shows/mamenkin-synok/episodes/2000001/";
    private SharedPreferences prefs;

    @Before public void setUp() {
        prefs = RuntimeEnvironment.getApplication().getSharedPreferences("watch", Context.MODE_PRIVATE);
        prefs.edit().clear().putLong("position:" + ONE, 754000L).putLong("duration:" + ONE, 4200000L)
                .putBoolean("watched:" + OTHER, true).putString("lastUrl", ONE)
                .putString(Show.MAMENKIN.key("lastUrl"), OTHER).putString(Show.MAMENKIN.key("catalog"), "[]")
                .putStringSet(Show.MAMENKIN.key("newEpisodes"), new HashSet<>(Arrays.asList(OTHER)))
                .putInt("quality", 720).putInt("nextDelay", 15).putBoolean("autoNext", true)
                .putString("updateSource", "https://example.org/release.json")
                .putString("lastNetworkError", "details").putLong("lastUpdateAttempt", 5L).commit();
    }

    @Test public void historyRoundTripsAndLeavesLocalSettingsAlone() throws Exception {
        String file = HistoryBackup.export(prefs);
        assertFalse(file.contains("example.org")); assertFalse(file.contains("lastNetworkError"));
        prefs.edit().clear().putString("updateSource", "https://mirror.example/release.json")
                .putLong("position:" + ONE, 1L).commit();
        HistoryBackup.Snapshot snapshot = HistoryBackup.parse(file);
        assertEquals(1, snapshot.watched);
        HistoryBackup.apply(prefs, snapshot);
        assertEquals(754000L, prefs.getLong("position:" + ONE, 0));
        assertEquals(4200000L, prefs.getLong("duration:" + ONE, 0));
        assertTrue(prefs.getBoolean("watched:" + OTHER, false));
        assertEquals(OTHER, prefs.getString(Show.MAMENKIN.key("lastUrl"), ""));
        assertEquals(new HashSet<>(Arrays.asList(OTHER)), prefs.getStringSet(Show.MAMENKIN.key("newEpisodes"), null));
        assertEquals(720, prefs.getInt("quality", 0)); assertEquals(15, prefs.getInt("nextDelay", 0));
        assertTrue(prefs.getBoolean("autoNext", false));
        assertEquals("https://mirror.example/release.json", prefs.getString("updateSource", ""));
        assertEquals(ONE, new WatchState(prefs).resumeUrl(Show.MAMA));
    }

    @Test public void damagedOrForeignFilesAreRejectedBeforeAnythingChanges() throws Exception {
        JSONObject valid = new JSONObject(HistoryBackup.export(prefs));
        String[] bad = {
                "{}", "not json",
                new JSONObject(valid.toString()).put("format", "other").toString(),
                new JSONObject(valid.toString()).put("version", 2).toString(),
                withData(valid, "watched:" + ONE, "yes"),
                withData(valid, "position:" + ONE, -5),
                withData(valid, "lastUrl", "https://evil.example/shows/mama-v-16/episodes/1/"),
                deep(100_000), deep(9),
                deep(100_000).replace("{\"format\"", "{a:'\"',\"format\""),
        };
        for (String text : bad) {
            try { HistoryBackup.parse(text); fail("accepted: " + text); }
            catch (IOException expected) { }
        }
        assertEquals(754000L, prefs.getLong("position:" + ONE, 0));
    }

    @Test public void unknownKeysAndForeignEpisodeUrlsAreIgnored() throws Exception {
        JSONObject file = new JSONObject(HistoryBackup.export(prefs));
        file.getJSONObject("data").put("updateSource", "https://evil.example/r.json")
                .put("position:https://evil.example/x", 5).put("lastUpdateAttempt", 1);
        HistoryBackup.Snapshot snapshot = HistoryBackup.parse(file.toString());
        assertFalse(snapshot.values.containsKey("updateSource"));
        assertFalse(snapshot.values.containsKey("position:https://evil.example/x"));
        assertFalse(snapshot.values.containsKey("lastUpdateAttempt"));
    }

    @Test public void previousHistoryIsKeptBeforeRestoreAndCanBeRestored() throws Exception {
        File dir = RuntimeEnvironment.getApplication().getFilesDir();
        HistoryBackup.keepPrevious(prefs, dir);
        File copy = HistoryBackup.previousCopy(dir);
        assertTrue(copy.isFile());
        prefs.edit().putLong("position:" + ONE, 99L).commit();
        HistoryBackup.apply(prefs, HistoryBackup.parse(HistoryBackup.read(copy)));
        assertEquals(754000L, prefs.getLong("position:" + ONE, 0));
    }

    @Test public void anyPlayerQualityRoundTripsIncludingThePreRestoreCopy() throws Exception {
        prefs.edit().putInt("quality", 360).commit();
        HistoryBackup.Snapshot snapshot = HistoryBackup.parse(HistoryBackup.export(prefs));
        assertEquals(360, snapshot.values.get("quality"));
        File dir = RuntimeEnvironment.getApplication().getFilesDir();
        HistoryBackup.keepPrevious(prefs, dir);
        assertEquals(754000L, HistoryBackup.parse(HistoryBackup.read(HistoryBackup.previousCopy(dir))).values.get("position:" + ONE));
    }

    @Test public void unusableViewingSettingsAreSkippedWithoutLosingHistory() throws Exception {
        JSONObject file = new JSONObject(HistoryBackup.export(prefs));
        file.getJSONObject("data").put("quality", 99999).put("selectedShow", "unknown-show").put("nextDelay", 2);
        HistoryBackup.Snapshot snapshot = HistoryBackup.parse(file.toString());
        assertFalse(snapshot.values.containsKey("quality"));
        assertFalse(snapshot.values.containsKey("selectedShow"));
        assertFalse(snapshot.values.containsKey("nextDelay"));
        assertEquals(754000L, snapshot.values.get("position:" + ONE));
    }

    @Test public void restoreNeverTouchesUpdateSettingsOrTheCatalogCache() throws Exception {
        JSONObject file = new JSONObject(HistoryBackup.export(prefs));
        file.getJSONObject("data").put("autoCheckUpdates", true).put(Show.MAMA.key("catalog"), "[]");
        prefs.edit().putBoolean("autoCheckUpdates", false).putString(Show.MAMA.key("catalog"), "[{\"local\":1}]").commit();
        HistoryBackup.apply(prefs, HistoryBackup.parse(file.toString()));
        assertFalse(prefs.getBoolean("autoCheckUpdates", true));
        assertEquals("https://example.org/release.json", prefs.getString("updateSource", ""));
        assertEquals(5L, prefs.getLong("lastUpdateAttempt", 0));
        assertEquals("[{\"local\":1}]", prefs.getString(Show.MAMA.key("catalog"), ""));
    }

    @Test public void oversizedOrNonEpisodeHistoryKeysAreIgnored() throws Exception {
        StringBuilder junk = new StringBuilder("position:https://www.u-tv.ru/shows/mama-v-16/");
        while (junk.length() < 5000) junk.append('x');
        JSONObject file = new JSONObject(HistoryBackup.export(prefs));
        file.getJSONObject("data").put(junk.toString(), 1).put("position:https://www.u-tv.ru/shows/mama-v-16/", 2);
        HistoryBackup.Snapshot snapshot = HistoryBackup.parse(file.toString());
        assertFalse(snapshot.values.containsKey(junk.toString()));
        assertFalse(snapshot.values.containsKey("position:https://www.u-tv.ru/shows/mama-v-16/"));
    }

    private static String deep(int levels) {
        StringBuilder text = new StringBuilder("{\"format\":\"utv-history\",\"version\":1,\"data\":{\"x\":");
        for (int i = 0; i < levels; i++) text.append('[');
        for (int i = 0; i < levels; i++) text.append(']');
        return text.append("}}").toString();
    }

    private static String withData(JSONObject valid, String key, Object value) throws Exception {
        JSONObject copy = new JSONObject(valid.toString());
        copy.getJSONObject("data").put(key, value);
        return copy.toString();
    }
}
