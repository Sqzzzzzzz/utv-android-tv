package dev.mark.utvremote;

import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.HashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.Collections;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Keeps the original position/history keys compatible with previous APKs. */
final class WatchState {
    private static final Pattern MINUTES = Pattern.compile("(\\d{1,4})\\s*(?:мин|m)(?:[^а-яa-z]|$)", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern HOURS = Pattern.compile("(\\d{1,3})\\s*(?:час(?:а|ов)?|ч|h)(?:[^а-яa-z]|$)", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    final SharedPreferences prefs;
    WatchState(SharedPreferences prefs) { this.prefs = prefs; }
    List<CatalogRepository.Episode> cachedCatalog(Show show) {
        List<CatalogRepository.Episode> episodes = new ArrayList<>();
        try {
            JSONArray list = new JSONArray(prefs.getString(show.key("catalog"), "[]"));
            for (int i = 0; i < list.length(); i++) {
                JSONObject item = list.optJSONObject(i);
                if (item == null) continue;
                episodes.add(new CatalogRepository.Episode(item.optInt("s"), item.optInt("n"), item.optString("u"),
                        item.optString("i"), item.optString("d"), item.optString("t")));
            }
        } catch (org.json.JSONException ignored) { }
        return CatalogRepository.orderedUnique(episodes, show);
    }
    boolean watched(String url) { return prefs.getBoolean("watched:" + url, false); }
    boolean isNew(Show show, String url) { return !watched(url) && prefs.getStringSet(show.key("newEpisodes"), Collections.emptySet()).contains(url); }
    void opened(Show show, String url) {
        Set<String> fresh = new HashSet<>(prefs.getStringSet(show.key("newEpisodes"), new HashSet<>()));
        fresh.remove(url);
        prefs.edit().putStringSet(show.key("newEpisodes"), fresh).putBoolean("watched:" + url, false).apply();
    }
    void mark(Show show, String url, boolean watched) {
        Set<String> fresh = new HashSet<>(prefs.getStringSet(show.key("newEpisodes"), new HashSet<>())); fresh.remove(url);
        SharedPreferences.Editor edit = prefs.edit().putBoolean("watched:" + url, watched).putStringSet(show.key("newEpisodes"), fresh);
        if (watched) edit.putLong("position:" + url, 0);
        edit.apply();
    }
    void resetProgress(Show show, String url) {
        if (show.episodeId(url) == null) return;
        boolean resume = url.equals(resumeUrl(show));
        SharedPreferences.Editor edit = prefs.edit().remove("position:" + url);
        if (resume || url.equals(prefs.getString(show.key("lastUrl"), "")))
            edit.remove(show.key("lastUrl")).remove(show.key("lastTitle"));
        edit.apply();
    }
    void catalogUpdated(Show show, List<CatalogRepository.Episode> episodes) {
        Set<String> known = new HashSet<>(prefs.getStringSet(show.key("knownEpisodes"), new HashSet<>()));
        boolean initialized = prefs.getBoolean(show.key("knownInitialized"), false);
        if (!initialized) {
            try {
                JSONArray old = new JSONArray(prefs.getString(show.key("catalog"), "[]"));
                for (int i = 0; i < old.length(); i++) {
                    JSONObject item = old.optJSONObject(i);
                    if (item == null) continue;
                    String url = item.optString("u");
                    if (show.episodeId(url) != null) known.add(url);
                }
            } catch (Exception ignored) { }
            initialized = !known.isEmpty();
        }
        Set<String> fresh = new HashSet<>(prefs.getStringSet(show.key("newEpisodes"), new HashSet<>()));
        for (CatalogRepository.Episode e : episodes) {
            if (initialized && !known.contains(e.url) && !watched(e.url)) fresh.add(e.url);
            known.add(e.url);
        }
        prefs.edit().putStringSet(show.key("knownEpisodes"), known).putStringSet(show.key("newEpisodes"), fresh)
                .putBoolean(show.key("knownInitialized"), true).apply();
    }
    long duration(String url, String siteDuration) {
        long actual = prefs.getLong("duration:" + url, 0);
        if (actual > 0) return actual;
        if (siteDuration.matches("[0-9]{1,4}")) return Long.parseLong(siteDuration) * 60_000;
        Matcher hours = HOURS.matcher(siteDuration), minutes = MINUTES.matcher(siteDuration);
        long total = hours.find() ? Long.parseLong(hours.group(1)) * 60 : 0;
        if (minutes.find()) total += Long.parseLong(minutes.group(1));
        return total * 60_000;
    }
    int progress(String url, String siteDuration) {
        if (watched(url)) return 1000;
        long duration = duration(url, siteDuration);
        return duration <= 0 ? 0 : (int) Math.min(1000, Math.max(0, prefs.getLong("position:" + url, 0)) * 1000.0 / duration);
    }
    String resumeUrl(Show show) {
        String last = prefs.getString(show.key("lastUrl"), "");
        if (show.episodeId(last) == null) return "";
        if (!watched(last)) return last;
        try {
            JSONArray catalog = new JSONArray(prefs.getString(show.key("catalog"), "[]")); boolean found = false;
            for (int i = 0; i < catalog.length(); i++) {
                JSONObject item = catalog.optJSONObject(i);
                if (item == null) continue;
                String url = item.optString("u");
                if (found && show.episodeId(url) != null && !watched(url)) return url;
                if (url.equals(last)) found = true;
            }
        } catch (Exception ignored) { }
        return "";
    }
    String title(Show show, String url) {
        try {
            JSONArray catalog = new JSONArray(prefs.getString(show.key("catalog"), "[]"));
            for (int i = 0; i < catalog.length(); i++) {
                JSONObject e = catalog.optJSONObject(i);
                if (e == null) continue;
                if (url.equals(e.optString("u"))) return show.title + " · " + e.getInt("s") + " сезон · " + e.getInt("n") + " серия";
            }
        } catch (Exception ignored) { }
        return prefs.getString(show.key("lastTitle"), show.title);
    }
}
