package dev.mark.utvremote;

import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/** Watch history in a portable file: survives a reinstall, which clears app data (allowBackup is off). */
final class HistoryBackup {
    static final String FORMAT = "utv-history";
    static final int VERSION = 1;
    static final int MAX_FILE = 4 * 1024 * 1024;
    private static final int MAX_ENTRIES = 50_000, MAX_TEXT = 300, MAX_KEY = 400, MAX_DEPTH = 8;
    private static final String[] EPISODE_KEYS = {"position:", "duration:", "watched:"};
    // The catalog is a cache of the site and is reloaded; restoring an old copy would only mislead resume.
    private static final String[] SHOW_KEYS = {"lastUrl", "lastTitle", "selectedSeason",
            "knownEpisodes", "newEpisodes", "knownInitialized"};

    private enum Type { BOOLEAN, INT, LONG, STRING, SET }

    /** Only history and playback preferences move between installs; update settings and diagnostics stay local. */
    private static Type type(String key) {
        if (key.length() > MAX_KEY) return null;
        for (String prefix : EPISODE_KEYS) {
            if (!key.startsWith(prefix)) continue;
            String url = key.substring(prefix.length());
            Show show = Show.fromUrl(url);
            if (show == null || show.episodeId(url) == null) return null;
            return prefix.equals("watched:") ? Type.BOOLEAN : Type.LONG;
        }
        for (Show show : Show.values()) for (String name : SHOW_KEYS) {
            if (!key.equals(show.key(name))) continue;
            switch (name) {
                case "selectedSeason": return Type.INT;
                case "knownEpisodes": case "newEpisodes": return Type.SET;
                case "knownInitialized": return Type.BOOLEAN;
                default: return Type.STRING;
            }
        }
        switch (key) {
            case "selectedShow": return Type.STRING;
            case "quality": case "nextDelay": return Type.INT;
            case "autoNext": return Type.BOOLEAN;
            default: return null;
        }
    }

    /** Viewing preferences are optional: a value the app no longer offers is skipped, never the whole file. */
    private static boolean setting(String key) {
        return key.equals("selectedShow") || key.equals("quality") || key.equals("nextDelay") || key.equals("autoNext");
    }

    /** org.json parses recursively; reject deep nesting before it can overflow the worker's stack. */
    static void checkDepth(String text) throws IOException {
        int depth = 0; boolean string = false, escaped = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (string) {
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == '"') string = false;
            } else if (c == '"') string = true;
            // Exports never use the lenient tokenizer's single quotes or comments, which could hide nesting.
            else if (c == '\'' || c == '/' || c == '#') throw new IOException("Файл истории повреждён.");
            else if (c == '{' || c == '[') { if (++depth > MAX_DEPTH) throw new IOException("Файл истории повреждён."); }
            else if (c == '}' || c == ']') depth--;
        }
    }

    static String export(SharedPreferences prefs) throws JSONException {
        JSONObject data = new JSONObject();
        for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            Type type = type(entry.getKey());
            Object value = entry.getValue();
            if (type == null || value == null) continue;
            data.put(entry.getKey(), value instanceof Set ? new JSONArray((Set<?>) value) : value);
        }
        return new JSONObject().put("format", FORMAT).put("version", VERSION).put("data", data).toString(1);
    }

    static final class Snapshot {
        final Map<String, Object> values;
        final int watched;
        Snapshot(Map<String, Object> values) {
            this.values = values;
            int count = 0;
            for (Map.Entry<String, Object> e : values.entrySet())
                if (e.getKey().startsWith("watched:") && Boolean.TRUE.equals(e.getValue())) count++;
            watched = count;
        }
    }

    /** Validates the whole file before anything is written, so a damaged file cannot half-replace history. */
    static Snapshot parse(String text) throws IOException {
        checkDepth(text);
        try {
            JSONObject root = new JSONObject(text);
            if (!FORMAT.equals(root.optString("format")) || root.optInt("version") != VERSION)
                throw new IOException("Это не файл истории «Ю».");
            JSONObject data = root.getJSONObject("data");
            if (data.length() > MAX_ENTRIES) throw new IOException("Файл истории слишком большой.");
            Map<String, Object> values = new java.util.HashMap<>();
            for (Iterator<String> keys = data.keys(); keys.hasNext(); ) {
                String key = keys.next();
                Type type = type(key);
                if (type == null) continue;
                try { values.put(key, value(key, type, data.get(key))); }
                catch (IOException invalid) { if (!setting(key)) throw invalid; }
            }
            return new Snapshot(values);
        } catch (JSONException | ClassCastException | IllegalArgumentException | StackOverflowError error) {
            throw new IOException("Файл истории повреждён.", error);
        }
    }

    private static Object value(String key, Type type, Object raw) throws IOException, JSONException {
        switch (type) {
            case BOOLEAN:
                if (raw instanceof Boolean) return raw;
                break;
            case INT:
                if (raw instanceof Integer || raw instanceof Long) {
                    long number = ((Number) raw).longValue();
                    if (number < 0 || number > 100_000) break;
                    int value = (int) number;
                    // The player stores any real track height (360, 576, 2160…), not only the settings presets.
                    if (key.equals("quality") && value > 4320) break;
                    if (key.equals("nextDelay") && (value < 5 || value > 30)) break;
                    return value;
                }
                break;
            case LONG:
                if (raw instanceof Integer || raw instanceof Long) {
                    long value = ((Number) raw).longValue();
                    if (value >= 0 && value <= 24L * 60 * 60 * 1000) return value;
                }
                break;
            case STRING:
                if (!(raw instanceof String)) break;
                String text = (String) raw;
                boolean lastUrl = false;
                for (Show show : Show.values()) lastUrl |= key.equals(show.key("lastUrl"));
                if (text.length() > MAX_TEXT) break;
                if (key.equals("selectedShow") && Show.fromSlug(text) == null) break;
                if (lastUrl && !text.isEmpty() && Show.fromUrl(text) == null) break;
                return text;
            case SET:
                if (!(raw instanceof JSONArray)) break;
                JSONArray list = (JSONArray) raw;
                if (list.length() > MAX_ENTRIES) break;
                Set<String> set = new HashSet<>();
                for (int i = 0; i < list.length(); i++) {
                    String url = list.getString(i);
                    if (Show.fromUrl(url) == null) throw new IOException("Файл истории повреждён.");
                    set.add(url);
                }
                return set;
        }
        throw new IOException("Файл истории повреждён.");
    }

    /** Replaces only transferable keys; the caller keeps a copy of the previous state first. */
    static void apply(SharedPreferences prefs, Snapshot snapshot) throws IOException {
        SharedPreferences.Editor edit = prefs.edit();
        for (String key : prefs.getAll().keySet()) if (type(key) != null) edit.remove(key);
        for (Map.Entry<String, Object> entry : snapshot.values.entrySet()) {
            Object value = entry.getValue();
            if (value instanceof Boolean) edit.putBoolean(entry.getKey(), (Boolean) value);
            else if (value instanceof Integer) edit.putInt(entry.getKey(), (Integer) value);
            else if (value instanceof Long) edit.putLong(entry.getKey(), (Long) value);
            else if (value instanceof String) edit.putString(entry.getKey(), (String) value);
            else {
                @SuppressWarnings("unchecked") Set<String> set = (Set<String>) value;
                edit.putStringSet(entry.getKey(), set);
            }
        }
        if (!edit.commit()) throw new IOException("Не удалось записать историю.");
    }

    static File previousCopy(File filesDir) { return new File(filesDir, "history-before-restore.json"); }

    /** Saves the current history atomically before it is replaced. */
    static void keepPrevious(SharedPreferences prefs, File filesDir) throws IOException {
        File target = previousCopy(filesDir), pending = new File(filesDir, target.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(pending)) {
            out.write(export(prefs).getBytes(StandardCharsets.UTF_8));
        } catch (JSONException error) { throw new IOException("Не удалось сохранить текущую историю.", error); }
        if ((target.exists() && !target.delete()) || !pending.renameTo(target)) {
            pending.delete();
            throw new IOException("Не удалось сохранить текущую историю.");
        }
    }

    static String read(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        UpdateRepository.copy(in, out, MAX_FILE);
        return out.toString(StandardCharsets.UTF_8.name());
    }

    static String read(File file) throws IOException {
        if (!file.isFile() || file.length() > MAX_FILE) throw new IOException("Копия истории не найдена.");
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }
}
