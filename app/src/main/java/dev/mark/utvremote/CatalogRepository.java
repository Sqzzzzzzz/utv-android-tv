package dev.mark.utvremote;


import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads public site pages on demand. No fixed video URLs or bundled episodes. */
public final class CatalogRepository {
    public static final String SHOW_URL = Show.MAMA.url();
    private static final Pattern EPISODE = Pattern.compile("(\\d+)\\s*сезон\\s*(\\d+)\\s*серия", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern SOURCE = Pattern.compile("[\"'](?:source|src)[\"']\\s*:\\s*[\"']([^\"']+)[\"']");
    private static final Pattern POSTER_WIDTH = Pattern.compile("@(\\d{1,5})x\\d+_");
    private static final Pattern SEASON_TAB = Pattern.compile("season-(\\d+)");
    private static final Comparator<Episode> ORDER = Comparator.comparingInt((Episode e) -> e.season).thenComparingInt(e -> e.number);

    public static final class Episode {
        public final int season, number;
        public final String url, image, duration, detail;
        public Episode(int season, int number, String url, String image, String duration, String detail) {
            this.season = season; this.number = number; this.url = url;
            this.image = image; this.duration = duration; this.detail = detail;
        }
        public String title() { return season + " сезон · " + number + " серия"; }
        @Override public boolean equals(Object other) {
            if (!(other instanceof Episode)) return false;
            Episode e = (Episode) other;
            return season == e.season && number == e.number && url.equals(e.url)
                    && image.equals(e.image) && duration.equals(e.duration) && detail.equals(e.detail);
        }
        @Override public int hashCode() { return Objects.hash(season, number, url, image, duration, detail); }
    }

    public List<Episode> loadCatalog() throws IOException {
        return loadCatalog(Show.MAMA);
    }
    public List<Episode> loadCatalog(Show show) throws IOException {
        return loadCatalog(show, new HttpRequests());
    }
    List<Episode> loadCatalog(Show show, HttpRequests requests) throws IOException {
        try {
            return validateCatalog(SiteHttp.fetch(show.url(), requests, "Каталог"), show);
        } catch (CatalogException first) {
            if (requests.isCancelled()) throw first;
            return validateCatalog(SiteHttp.fetch(show.url(), requests, null), show);
        }
    }
    static List<Episode> validateCatalog(Document page, Show show) throws CatalogException {
        List<Episode> result = parseCatalog(page, show);
        if (result.isEmpty()) throw new CatalogException("Не удалось найти серии. Возможно, сайт изменился.");
        Map<Integer, Integer> counts = new HashMap<>();
        for (Episode episode : result) counts.merge(episode.season, 1, Integer::sum);
        for (Element season : page.select("[data-season][data-total]")) {
            Matcher tab = SEASON_TAB.matcher(season.attr("data-tab"));
            if (!tab.matches()) continue;
            int number = positiveInt(tab.group(1));
            int total = positiveInt(season.attr("data-total"));
            if (number > 0 && counts.getOrDefault(number, 0) < total)
                throw new CatalogException("Сайт выдал неполный список " + number + " сезона. Обнови каталог позже.");
        }
        return result;
    }

    static List<Episode> parseCatalog(Document page) {
        return parseCatalog(page, Show.MAMA);
    }
    static List<Episode> parseCatalog(Document page, Show show) {
        List<Episode> result = new ArrayList<>();
        for (Element anchor : page.select("a[href*=\"episodes/\"]")) {
            Element name = anchor.selectFirst(".swiperGroup__name");
            Matcher match = EPISODE.matcher(name != null ? name.text() : anchor.text());
            if (!match.find()) continue;
            String url = resolveUrl(anchor, "href");
            String id = show.episodeId(url);
            if (id == null) continue;
            Element image = anchor.selectFirst("img");
            String poster = posterUrl(image);
            Element duration = anchor.selectFirst(".timeVideo");
            result.add(new Episode(positiveInt(match.group(1)), positiveInt(match.group(2)),
                    url, poster, duration == null ? "" : duration.text(),
                    image == null ? "" : image.attr("alt")));
        }
        return orderedUnique(result, show);
    }

    static List<Episode> orderedUnique(List<Episode> episodes, Show show) {
        List<Episode> result = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        Set<Long> slots = new HashSet<>();
        for (Episode episode : episodes) {
            String id = show.episodeId(episode.url);
            long slot = ((long) episode.season << 32) | episode.number;
            if (id == null || episode.season < 1 || episode.number < 1 || ids.contains(id) || slots.contains(slot)) continue;
            ids.add(id);
            slots.add(slot);
            result.add(episode);
        }
        result.sort(ORDER);
        return result;
    }

    static List<Episode> retainSavedUrls(List<Episode> loaded, List<Episode> saved, Show show) {
        Map<String, String> savedUrls = new HashMap<>();
        for (Episode episode : saved) savedUrls.put(show.episodeId(episode.url), episode.url);
        List<Episode> result = new ArrayList<>(loaded.size());
        for (Episode episode : loaded) {
            String url = savedUrls.getOrDefault(show.episodeId(episode.url), episode.url);
            result.add(url.equals(episode.url) ? episode : new Episode(episode.season, episode.number, url,
                    episode.image, episode.duration, episode.detail));
        }
        return result;
    }

    private static int positiveInt(String text) {
        try { return Math.max(0, Integer.parseInt(text.trim())); }
        catch (NumberFormatException ignored) { return 0; }
    }

    private static String resolveUrl(Element element, String attribute) {
        String value = element.attr(attribute).trim();
        if (value.isEmpty()) return "";
        try {
            URI url = URI.create(element.baseUri()).resolve(value);
            String address = url.toString();
            if (url.getRawFragment() != null) return address.substring(0, address.indexOf('#'));
            return address;
        }
        catch (IllegalArgumentException ignored) { return ""; }
    }

    /** Use the site's signed responsive image URLs, including its 2x variants. */
    static String posterUrl(Element image) {
        if (image == null) return "";
        String fallback = resolveUrl(image, "src");
        if (!isThumbnail(fallback)) fallback = resolveUrl(image, "data-src");
        Element picture = image.closest("picture");
        String best = isThumbnail(fallback) ? fallback : "";
        int bestWidth = posterWidth(best);
        if (picture == null) return best;
        for (Element source : picture.select("source[srcset], img[srcset]")) {
            for (String entry : source.attr("srcset").split(",")) {
                String candidate = entry.trim().split("\\s+")[0];
                try { candidate = URI.create(image.baseUri()).resolve(candidate).toString(); }
                catch (IllegalArgumentException ignored) { continue; }
                int width = posterWidth(candidate);
                if (width > bestWidth && width <= 1200) {
                    best = candidate;
                    bestWidth = width;
                }
            }
        }
        return best;
    }
    private static boolean isThumbnail(String url) {
        try { return isThumbnailUri(URI.create(url)); }
        catch (IllegalArgumentException ignored) { return false; }
    }
    static boolean isThumbnailUri(URI uri) {
        return HttpRequests.https(uri) && "img.u-tv.ru".equals(uri.getHost()) && HttpRequests.under(uri, "/");
    }
    private static int posterWidth(String url) {
        try {
            URI uri = URI.create(url);
            if (!isThumbnailUri(uri)) return 0;
            Matcher size = POSTER_WIDTH.matcher(uri.getPath());
            return size.find() ? Integer.parseInt(size.group(1)) : 0;
        } catch (IllegalArgumentException ignored) { return 0; }
    }

    public String resolvePoster(String episodeUrl) throws IOException {
        return resolvePoster(episodeUrl, new HttpRequests());
    }
    String resolvePoster(String episodeUrl, HttpRequests requests) throws IOException {
        return parsePoster(loadPlayer(episodeUrl, requests, false));
    }
    static String parsePoster(Document playerPage) throws IOException {
        for (Element meta : playerPage.select("meta[property=og:image], meta[name=og:image]")) {
            String url = resolveUrl(meta, "content");
            if (isOriginalPoster(url)) return url;
        }
        throw new IOException("Оригинальная обложка недоступна.");
    }

    static boolean isOriginalPoster(String url) {
        try {
            return isOriginalPosterUri(URI.create(url));
        } catch (IllegalArgumentException ignored) { return false; }
    }
    static boolean isOriginalPosterUri(URI uri) {
        return HttpRequests.https(uri) && "cdn.media1.ru".equals(uri.getHost())
                && HttpRequests.under(uri, "/static/videoplatform/posters/video/");
    }

    public String resolveStream(String episodeUrl) throws IOException {
        return resolveStream(episodeUrl, new HttpRequests());
    }
    String resolveStream(String episodeUrl, HttpRequests requests) throws IOException {
        Document player = loadPlayer(episodeUrl, requests, true);
        for (Element script : player.select("script:not([src])")) {
            String stream = findStream(script.data());
            if (stream != null) return stream;
        }
        throw new StreamUnavailableException("В плеере Media1 не найден HLS-поток.");
    }

    private Document loadPlayer(String episodeUrl, HttpRequests requests, boolean retry) throws IOException {
        Show show = Show.fromUrl(episodeUrl);
        if (show == null || show.episodeId(episodeUrl) == null) throw new IOException("Неверный адрес серии.");
        Document page = SiteHttp.fetch(episodeUrl, requests, retry ? "Страница выпуска" : null);
        return SiteHttp.fetch(parsePlayerUrl(page), requests, retry ? "Страница видеоплеера" : null);
    }

    static String parsePlayerUrl(Document page) throws IOException {
        // Current site markup uses a div; older episodes may still embed an iframe.
        for (Element player : page.select("[data-edge-player]")) {
            // Validate the declared absolute URL; jsoup's absUrl can discard user info.
            String playerUrl = player.attr("data-edge-player");
            if (isMediaUrl(playerUrl)) return playerUrl;
        }
        // The site's embedded player may be lazy-loaded. Read only trusted Media1 URLs.
        for (Element frame : page.select("iframe[src], iframe[data-src], iframe[data-lazy-src]")) {
            for (String attribute : new String[]{"src", "data-src", "data-lazy-src"}) {
                String playerUrl = resolveUrl(frame, attribute);
                if (isMediaUrl(playerUrl)) return playerUrl;
            }
        }
        for (Element link : page.select(".project__frame a[href]")) {
            try {
                URI uri = URI.create(resolveUrl(link, "href"));
                String host = uri.getHost();
                if (HttpRequests.https(uri) && ("www.ivi.ru".equals(host) || "ivi.ru".equals(host)))
                    throw new ExternalVideoException("Этот выпуск на сайте доступен через Иви.\nВстроенное видео пока недоступно.");
            } catch (IllegalArgumentException ignored) { }
        }
        throw new PlayerUnavailableException("На странице выпуска не найден поддерживаемый плеер Media1.");
    }

    static final class PlayerUnavailableException extends IOException {
        PlayerUnavailableException(String message) { super(message); }
    }
    static final class StreamUnavailableException extends IOException {
        StreamUnavailableException(String message) { super(message); }
    }
    static final class CatalogException extends IOException {
        CatalogException(String message) { super(message); }
    }
    public static final class ExternalVideoException extends IOException {
        ExternalVideoException(String message) { super(message); }
    }

    static String parseStream(String playerHtml) throws IOException {
        String stream = findStream(playerHtml);
        if (stream != null) return stream;
        throw new StreamUnavailableException("В плеере Media1 не найден HLS-поток.");
    }
    private static String findStream(String playerHtml) {
        Matcher match = SOURCE.matcher(playerHtml);
        while (match.find()) {
            String url = match.group(1).replace("\\/", "/").replace("\\u0026", "&");
            if (isMediaUrl(url) && URI.create(url).getPath().endsWith(".m3u8")) return url;
        }
        return null;
    }

    static boolean isSitePage(String url) {
        return Show.fromUrl(url) != null;
    }
    static boolean isEpisodePage(String url) {
        Show show = Show.fromUrl(url);
        return show != null && show.episodeId(url) != null;
    }
    static boolean isMediaUrl(String url) {
        try {
            return isMediaUri(URI.create(url));
        } catch (IllegalArgumentException ex) { return false; }
    }
    static boolean isMediaUri(URI uri) {
        return HttpRequests.https(uri) && ("cdn.media1.ru".equals(uri.getHost()) || "media.u-tv.ru".equals(uri.getHost()))
                && HttpRequests.under(uri, "/videos/");
    }
}
