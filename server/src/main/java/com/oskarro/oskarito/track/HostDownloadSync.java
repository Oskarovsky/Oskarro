package com.oskarro.oskarito.track;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Objects;

/**
 * Copies soundfiles.eu's download counter onto our tracks once an hour, from its public
 * metadata API (GET /json/{hash}). hostuje.net shows no counter, so its tracks use only ours.
 */
@Service
public class HostDownloadSync {

    private static final Logger log = LoggerFactory.getLogger(HostDownloadSync.class);

    private final TrackRepository tracks;
    private final ObjectMapper json;
    private final String base;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();

    public HostDownloadSync(TrackRepository tracks, ObjectMapper json,
                            @Value("${oskarro.soundfiles.base:https://soundfiles.eu}") String base) {
        this.tracks = tracks;
        this.json = json;
        this.base = base.replaceAll("/+$", "");
    }

    @Scheduled(fixedDelay = 3_600_000, initialDelayString = "${oskarro.downloads.sync-delay:120000}")
    public int syncAll() {
        int updated = 0;
        for (Track track : tracks.onSoundfiles()) {
            Integer count = fetch(TrackSocialService.soundfilesId(track.getUrl()));
            if (count != null && !count.equals(track.getHostDownloads())) {
                tracks.setHostDownloads(track.getId(), count);
                updated++;
            }
            pause();
        }
        if (updated > 0) {
            log.info("soundfiles download counters: {} tracks updated", updated);
        }
        return updated;
    }

    private Integer fetch(String id) {
        if (id == null) {
            return null;
        }
        try {
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(base + "/json/" + id))
                    .timeout(Duration.ofSeconds(10)).header("User-Agent", "VIXA").GET().build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                return null;
            }
            JsonNode downloads = json.readTree(response.body()).path("downloads");
            return downloads.isNumber() || downloads.isTextual() ? Integer.valueOf(Objects.requireNonNull(downloads.asText()).trim()) : null;
        } catch (Exception ex) {
            log.debug("soundfiles counter for {} unavailable: {}", id, ex.getMessage());
            return null;
        }
    }

    /** A short gap between requests, to stay a polite guest on soundfiles.eu. */
    private static void pause() {
        try {
            Thread.sleep(250);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
