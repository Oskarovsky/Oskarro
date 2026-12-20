package com.oskarro.oskarito.admin;

import com.oskarro.oskarito.track.CoverFinder;
import com.oskarro.oskarito.track.Track;
import com.oskarro.oskarito.track.TrackSocialService;
import com.oskarro.oskarito.user.User;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Admin bulk upload: the browser sends each mp3 in small pieces (under nginx's 2 MB body limit),
 * then a background job puts the whole file on soundfiles.eu and adds the track with the given name.
 */
@Service
public class BulkUploadService {

    private static final Logger log = LoggerFactory.getLogger(BulkUploadService.class);
    static final long MAX_SIZE = 500L * 1024 * 1024;
    static final int MAX_CHUNK = 1536 * 1024;
    private static final Duration KEEP = Duration.ofHours(12);
    static final String SITE_MARK = "[oskarro.com]";

    public enum Status { RECEIVING, QUEUED, UPLOADING, DONE, FAILED }

    public record UploadView(String id, String fileName, long size, long received, Status status,
                             String error, Integer trackId, String url, String title, String cover) {
    }

    public record Publish(String artist, String title, String version, String genre) {
    }

    private final SoundfilesUploader soundfiles;
    private final TrackSocialService tracks;
    private final CoverFinder covers;
    private final Path dir;
    private final Map<String, Upload> uploads = new ConcurrentHashMap<>();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "soundfiles-upload");
        thread.setDaemon(true);
        return thread;
    });

    public BulkUploadService(SoundfilesUploader soundfiles, TrackSocialService tracks, CoverFinder covers,
                             @Value("${oskarro.upload.tmp:${java.io.tmpdir}/vixa-uploads}") String dir) {
        this.soundfiles = soundfiles;
        this.tracks = tracks;
        this.covers = covers;
        this.dir = Path.of(dir);
    }

    public Map<String, Object> settings() {
        return Map.of("configured", soundfiles.configured(), "account", soundfiles.account(),
                "maxSize", MAX_SIZE, "chunkSize", MAX_CHUNK);
    }

    public UploadView start(String fileName, long size, User owner) {
        String name = fileName == null ? "" : Path.of(fileName.trim()).getFileName().toString();
        if (!name.toLowerCase().endsWith(".mp3")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Tylko pliki .mp3");
        }
        if (size <= 0 || size > MAX_SIZE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Plik musi mieć od 1 B do 500 MB");
        }
        Upload upload = new Upload(UUID.randomUUID().toString(), name, size, owner);
        try {
            Files.createDirectories(dir);
            Files.createFile(upload.path(dir));
        } catch (IOException ex) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Nie można zapisać pliku tymczasowego");
        }
        uploads.put(upload.id, upload);
        return upload.view();
    }

    public UploadView chunk(String id, long offset, InputStream body) {
        Upload upload = require(id);
        synchronized (upload) {
            if (upload.status != Status.RECEIVING) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Plik jest już cały");
            }
            if (offset != upload.received) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Oczekiwano kawałka od bajtu " + upload.received);
            }
            try {
                byte[] bytes = body.readNBytes(MAX_CHUNK + 1);
                if (bytes.length == 0 || bytes.length > MAX_CHUNK || upload.received + bytes.length > upload.size) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Zły rozmiar kawałka");
                }
                Files.write(upload.path(dir), bytes, StandardOpenOption.APPEND);
                upload.received += bytes.length;
                upload.touched = Instant.now();
            } catch (IOException ex) {
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Nie można zapisać kawałka");
            }
            return upload.view();
        }
    }

    public UploadView publish(String id, Publish meta) {
        Upload upload = require(id);
        if (meta == null || blank(meta.artist()) || blank(meta.title()) || blank(meta.genre())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Podaj wykonawcę, tytuł i gatunek");
        }
        synchronized (upload) {
            if (upload.received != upload.size) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Plik nie dotarł jeszcze w całości");
            }
            if (upload.status != Status.RECEIVING && upload.status != Status.FAILED) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Ten plik jest już wysyłany");
            }
            if (!looksLikeMp3(upload.path(dir))) {
                upload.status = Status.FAILED;
                upload.error = "To nie wygląda na plik mp3";
                return upload.view();
            }
            upload.meta = meta;
            upload.status = Status.QUEUED;
            upload.error = null;
            upload.title = meta.artist().trim() + " - " + meta.title().trim();
        }
        worker.submit(() -> run(upload));
        return upload.view();
    }

    public UploadView get(String id) {
        return require(id).view();
    }

    public List<UploadView> recent() {
        return uploads.values().stream()
                .sorted(Comparator.comparing((Upload upload) -> upload.created).reversed())
                .map(Upload::view)
                .toList();
    }

    private void run(Upload upload) {
        upload.status = Status.UPLOADING;
        Publish meta = upload.meta;
        try {
            String fileId = soundfiles.upload(upload.path(dir), soundfilesName(meta));
            Track incoming = Track.builder()
                    .artist(meta.artist()).title(meta.title()).version(meta.version())
                    .genre(meta.genre()).url("https://soundfiles.eu/" + fileId)
                    .build();
            Track saved = tracks.share(incoming, upload.owner);
            upload.trackId = saved.getId();
            upload.url = saved.getUrl();
            CoverFinder.Found cover = covers.apply(saved);
            upload.cover = cover == null ? null : cover.source().name();
            upload.status = Status.DONE;
            Files.deleteIfExists(upload.path(dir));
        } catch (ResponseStatusException ex) {
            fail(upload, ex.getReason());
        } catch (SoundfilesUploader.UploadException ex) {
            fail(upload, ex.getMessage());
        } catch (Exception ex) {
            log.warn("Bulk upload {} failed", upload.fileName, ex);
            fail(upload, "Nieoczekiwany błąd: " + ex.getMessage());
        }
        upload.touched = Instant.now();
    }

    /** The name shown on soundfiles.eu: "Artist - Title (Version) [oskarro.com]", so listeners there know where it comes from. */
    static String soundfilesName(Publish meta) {
        String version = meta.version() == null || meta.version().isBlank() ? "" : " (" + meta.version().trim() + ")";
        return meta.artist().trim() + " - " + meta.title().trim() + version + " " + SITE_MARK;
    }

    private void fail(Upload upload, String message) {
        upload.status = Status.FAILED;
        upload.error = message;
    }

    /** Drops finished and abandoned uploads (and their temporary files) after a few hours. */
    @Scheduled(fixedDelay = 3_600_000, initialDelay = 3_600_000)
    void cleanUp() {
        Instant limit = Instant.now().minus(KEEP);
        uploads.values().removeIf(upload -> {
            if (upload.touched.isAfter(limit) || upload.status == Status.QUEUED || upload.status == Status.UPLOADING) {
                return false;
            }
            try {
                Files.deleteIfExists(upload.path(dir));
            } catch (IOException ignored) {
                // The file is gone with the next restart anyway.
            }
            return true;
        });
    }

    @PreDestroy
    void stop() {
        worker.shutdownNow();
    }

    private Upload require(String id) {
        Upload upload = id == null ? null : uploads.get(id);
        if (upload == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Nie ma takiego wysyłania");
        }
        return upload;
    }

    /** An ID3 tag or an MPEG frame sync at the start; keeps random files off soundfiles. */
    private static boolean looksLikeMp3(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            byte[] head = in.readNBytes(3);
            return head.length == 3 && ((head[0] == 'I' && head[1] == 'D' && head[2] == '3')
                    || ((head[0] & 0xFF) == 0xFF && (head[1] & 0xE0) == 0xE0));
        } catch (IOException ex) {
            return false;
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static final class Upload {
        final String id;
        final String fileName;
        final long size;
        final User owner;
        final Instant created = Instant.now();
        volatile Instant touched = created;
        volatile long received;
        volatile Status status = Status.RECEIVING;
        volatile String error;
        volatile Integer trackId;
        volatile String url;
        volatile String title;
        volatile String cover;
        volatile Publish meta;

        Upload(String id, String fileName, long size, User owner) {
            this.id = id;
            this.fileName = fileName;
            this.size = size;
            this.owner = owner;
        }

        Path path(Path dir) {
            return dir.resolve(id + ".mp3");
        }

        UploadView view() {
            return new UploadView(id, fileName, size, received, status, error, trackId, url, title, cover);
        }
    }
}
