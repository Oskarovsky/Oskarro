package com.oskarro.oskarito.track;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Finds a cover for a track: the original release artwork from the Deezer or iTunes catalogue
 * (public search APIs), cropped to a square. When nothing matches well enough it draws one
 * in the genre's colours with the artist and title, so no track is left without a picture.
 */
@Service
public class CoverFinder {

    private static final Logger log = LoggerFactory.getLogger(CoverFinder.class);
    private static final int MAX_IMAGE = 2 * 1024 * 1024;
    private static final Map<String, Color[]> PALETTES = Map.ofEntries(
            Map.entry("CLUB", colors(0x3b1a78, 0xc2187a)), Map.entry("DANCE", colors(0xff3d7f, 0xff9a3d)),
            Map.entry("RETRO", colors(0xff5f6d, 0xffc371)), Map.entry("HOUSE", colors(0x0f6b74, 0x2f80ed)),
            Map.entry("VIXA", colors(0xff00a8, 0x5b2bff)), Map.entry("BASS_HOUSE", colors(0x141e5a, 0x7b2ff7)),
            Map.entry("TECHNO", colors(0x1b1b1f, 0x8c1c1c)), Map.entry("BIG_ROOM", colors(0x2a1b5c, 0xf2a03d)),
            Map.entry("TRANCE", colors(0x0bb4d8, 0x6a3cff)), Map.entry("ELECTRO", colors(0x0d7a4f, 0x18c6b3)),
            Map.entry("DISCO_POLO", colors(0xc8102e, 0xf5b700)), Map.entry("HANDS_UP", colors(0x00c6a7, 0x1e3c72)),
            Map.entry("POP", colors(0xff6ec4, 0x7873f5)));

    public enum Source { DEEZER, ITUNES, GENERATED }

    public record Found(Source source, String matched) {
    }

    private final CoverStorage storage;
    private final ObjectMapper json;
    private final String deezer;
    private final String itunes;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    public CoverFinder(CoverStorage storage, ObjectMapper json,
                       @Value("${oskarro.covers.deezer:https://api.deezer.com}") String deezer,
                       @Value("${oskarro.covers.itunes:https://itunes.apple.com}") String itunes) {
        this.storage = storage;
        this.json = json;
        this.deezer = deezer;
        this.itunes = itunes;
    }

    /** Finds and saves a cover for the track; never throws. Null only when even drawing one failed. */
    public Found apply(Track track) {
        String artist = mainArtist(track.getArtist());
        String title = cleanTitle(track.getTitle());
        for (Candidate candidate : candidates(artist, title)) {
            if (!matches(candidate, artist, title)) {
                continue;
            }
            try {
                byte[] image = download(candidate.image);
                storage.write(track.getId(), CoverImages.squareCover(image));
                return new Found(candidate.source, candidate.artist + " – " + candidate.title);
            } catch (Exception ex) {
                log.info("Cover {} for track {} unusable: {}", candidate.image, track.getId(), ex.getMessage());
            }
        }
        try {
            storage.write(track.getId(), CoverImages.jpeg(draw(track)));
            return new Found(Source.GENERATED, null);
        } catch (Throwable ex) {
            // A server without fonts cannot draw text; the track then keeps the genre artwork.
            log.warn("Drawing a cover for track {} failed", track.getId(), ex);
            return null;
        }
    }

    private List<Candidate> candidates(String artist, String title) {
        List<Candidate> found = new ArrayList<>();
        if (title.isBlank()) {
            return found;
        }
        found.addAll(deezer("artist:\"" + artist + "\" track:\"" + title + "\""));
        found.addAll(deezer(artist + " " + title));
        found.addAll(itunes(artist + " " + title));
        return found;
    }

    private List<Candidate> deezer(String query) {
        List<Candidate> list = new ArrayList<>();
        JsonNode data = getJson(deezer + "/search?limit=10&q=" + enc(query)).path("data");
        for (JsonNode item : data) {
            String image = item.path("album").path("cover_xl").asText("");
            if (!image.isBlank()) {
                list.add(new Candidate(Source.DEEZER, item.path("artist").path("name").asText(""), item.path("title").asText(""), image));
            }
        }
        return list;
    }

    private List<Candidate> itunes(String query) {
        List<Candidate> list = new ArrayList<>();
        JsonNode results = getJson(itunes + "/search?entity=song&limit=10&term=" + enc(query)).path("results");
        for (JsonNode item : results) {
            String image = item.path("artworkUrl100").asText("");
            if (!image.isBlank()) {
                list.add(new Candidate(Source.ITUNES, item.path("artistName").asText(""), item.path("trackName").asText(""),
                        image.replace("100x100bb", "1000x1000bb")));
            }
        }
        return list;
    }

    private JsonNode getJson(String url) {
        try {
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(12)).header("User-Agent", "VIXA").GET().build(), HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200 ? json.readTree(response.body()) : json.createObjectNode();
        } catch (Exception ex) {
            log.info("Cover search {} failed: {}", url, ex.getMessage());
            return json.createObjectNode();
        }
    }

    private byte[] download(String url) throws Exception {
        URI uri = URI.create(url);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (!(host.endsWith(".dzcdn.net") || host.endsWith(".mzstatic.com") || host.equals("127.0.0.1"))) {
            throw new IllegalArgumentException("unexpected image host " + host);
        }
        HttpResponse<byte[]> response = http.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15))
                .header("User-Agent", "VIXA").GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200 || response.body().length == 0 || response.body().length > MAX_IMAGE) {
            throw new IllegalStateException("HTTP " + response.statusCode() + ", " + response.body().length + " B");
        }
        return response.body();
    }

    /** The found song must be by the same artist and share most words of the title — no random album art. */
    static boolean matches(Candidate candidate, String artist, String title) {
        String wantedArtist = normalize(artist);
        String gotArtist = normalize(candidate.artist);
        if (wantedArtist.isBlank() || gotArtist.isBlank()
                || !(gotArtist.contains(wantedArtist) || wantedArtist.contains(gotArtist))) {
            return false;
        }
        Set<String> wanted = words(cleanTitle(title));
        Set<String> got = words(cleanTitle(candidate.title));
        if (wanted.isEmpty() || got.isEmpty()) {
            return false;
        }
        long shared = wanted.stream().filter(got::contains).count();
        return shared * 2 >= Math.max(wanted.size(), got.size()) + 1
                || (shared == wanted.size() && got.size() <= wanted.size() + 1);
    }

    /** "Chamillionaire Ft. Krayzie Bone X Gaddi" → "Chamillionaire": the catalogue lists the lead artist. */
    static String mainArtist(String artist) {
        String value = artist == null ? "" : artist;
        String[] parts = value.split("(?i)\\s+(?:ft\\.?|feat\\.?|featuring|x|vs\\.?|&|and|i|oraz)\\s+|,\\s*");
        return parts.length == 0 ? "" : parts[0].replaceAll("\\s*\\([^)]*\\)", "").trim();
    }

    /** Drops "(Remix)", "[Extended]" and the like, which catalogues name differently. */
    static String cleanTitle(String title) {
        return (title == null ? "" : title).replaceAll("\\s*[(\\[][^)\\]]*[)\\]]", "").trim();
    }

    private static Set<String> words(String value) {
        return new HashSet<>(Arrays.stream(normalize(value).split(" ")).filter(word -> !word.isBlank()).toList());
    }

    private static String normalize(String value) {
        String plain = Normalizer.normalize(value == null ? "" : value, Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "").replace('ł', 'l').replace('Ł', 'L');
        return plain.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
    }

    /** A square cover in the genre's colours: artist, title and a VIXA mark. */
    static BufferedImage draw(Track track) {
        int size = 600;
        Color[] palette = PALETTES.getOrDefault(track.getGenre() == null ? "" : track.getGenre(), PALETTES.get("CLUB"));
        BufferedImage image = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setPaint(new GradientPaint(0, 0, palette[0], size, size, palette[1]));
        g.fillRect(0, 0, size, size);
        g.setColor(new Color(255, 255, 255, 34));
        g.setStroke(new BasicStroke(3));
        for (int r = 90; r < 900; r += 70) {
            g.drawOval(size - r / 2 - 40, size - r / 2 - 40, r, r);
        }
        g.setColor(new Color(0, 0, 0, 70));
        g.fillRect(0, size - 230, size, 230);

        g.setColor(Color.WHITE);
        Font titleFont = new Font(Font.SANS_SERIF, Font.BOLD, 54);
        List<String> titleLines = wrap(g, cleanTitle(track.getTitle()).toUpperCase(Locale.ROOT), titleFont, size - 80, 2);
        int y = size - 230 + 70;
        g.setFont(titleFont);
        for (String line : titleLines) {
            g.drawString(line, 40, y);
            y += 58;
        }
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 30));
        g.setColor(new Color(255, 255, 255, 220));
        List<String> artistLine = wrap(g, track.getArtist() == null ? "" : track.getArtist(), g.getFont(), size - 80, 1);
        if (!artistLine.isEmpty()) {
            g.drawString(artistLine.get(0), 40, Math.min(y + 6, size - 30));
        }
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 30));
        g.setColor(new Color(255, 255, 255, 200));
        g.drawString("VIXA", 40, 64);
        g.dispose();
        return image;
    }

    private static List<String> wrap(Graphics2D g, String text, Font font, int width, int maxLines) {
        FontMetrics metrics = g.getFontMetrics(font);
        List<String> lines = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        for (String word : text.trim().split("\\s+")) {
            String next = line.isEmpty() ? word : line + " " + word;
            if (metrics.stringWidth(next) <= width || line.isEmpty()) {
                line = new StringBuilder(next);
            } else {
                lines.add(line.toString());
                line = new StringBuilder(word);
            }
        }
        if (!line.isEmpty()) {
            lines.add(line.toString());
        }
        if (lines.size() > maxLines) {
            List<String> kept = new ArrayList<>(lines.subList(0, maxLines));
            String last = kept.get(maxLines - 1);
            while (metrics.stringWidth(last + "…") > width && last.length() > 1) {
                last = last.substring(0, last.length() - 1);
            }
            kept.set(maxLines - 1, last + "…");
            return kept;
        }
        return lines;
    }

    private static Color[] colors(int from, int to) {
        return new Color[]{new Color(from), new Color(to)};
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    record Candidate(Source source, String artist, String title, String image) {
    }
}
