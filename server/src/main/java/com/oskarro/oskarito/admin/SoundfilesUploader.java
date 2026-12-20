package com.oskarro.oskarito.admin;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Uploads an mp3 to soundfiles.eu with the site's own account, the same way its upload page does:
 * log in with the form, then initiate → parts → complete on its multipart endpoints.
 * soundfiles.eu has no public upload API, so this follows the page and may need a touch-up if they change it.
 */
@Service
public class SoundfilesUploader {

    private static final Logger log = LoggerFactory.getLogger(SoundfilesUploader.class);
    private static final Pattern TOKEN_INPUT = Pattern.compile("name=\"_token\"\\s+value=\"([^\"]+)\"");
    private static final Pattern FILE_LINK = Pattern.compile("soundfiles\\.eu/([A-Za-z0-9]{12})(?:/file)?");
    private static final Pattern ID = Pattern.compile("^[A-Za-z0-9]{12}$");

    private final String base;
    private final String login;
    private final String password;
    private final ObjectMapper json;
    private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
    private final HttpClient http;
    private boolean loggedIn;

    public SoundfilesUploader(@Value("${oskarro.soundfiles.base:https://soundfiles.eu}") String base,
                              @Value("${oskarro.soundfiles.login:}") String login,
                              @Value("${oskarro.soundfiles.password:}") String password,
                              ObjectMapper json) {
        this.base = base.replaceAll("/+$", "");
        this.login = login;
        this.password = password;
        this.json = json;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .cookieHandler(cookies)
                .build();
    }

    public boolean configured() {
        return !login.isBlank() && !password.isBlank();
    }

    public String account() {
        return login;
    }

    /** Sends the file and returns its 12-character soundfiles id. Calls are serialised: one session, one upload at a time. */
    public synchronized String upload(Path file, String displayName) {
        if (!configured()) {
            throw new UploadException("Brak konta soundfiles.eu na serwerze (SOUNDFILES_LOGIN / SOUNDFILES_PASSWORD).");
        }
        try {
            if (!loggedIn) {
                logIn();
            }
            try {
                return send(file, displayName);
            } catch (SessionExpired expired) {
                logIn();
                return send(file, displayName);
            }
        } catch (IOException ex) {
            throw new UploadException("Nie udało się połączyć z soundfiles.eu: " + ex.getMessage());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new UploadException("Wysyłanie przerwane.");
        }
    }

    private void logIn() throws IOException, InterruptedException {
        loggedIn = false;
        cookies.getCookieStore().removeAll();
        HttpResponse<String> page = http.send(get("/login"), HttpResponse.BodyHandlers.ofString());
        Matcher token = TOKEN_INPUT.matcher(page.body());
        if (page.statusCode() != 200 || !token.find()) {
            throw new UploadException("Strona logowania soundfiles.eu się zmieniła (HTTP " + page.statusCode() + ").");
        }
        String form = "_token=" + enc(token.group(1)) + "&login=" + enc(login) + "&password=" + enc(password) + "&remember=1";
        HttpResponse<String> result = http.send(request("/login")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString());
        String location = result.headers().firstValue("location").orElse("");
        if (result.statusCode() / 100 != 3 || location.contains("/login")) {
            throw new UploadException("soundfiles.eu nie przyjęło loginu lub hasła.");
        }
        loggedIn = true;
    }

    private String send(Path file, String displayName) throws IOException, InterruptedException {
        long size = Files.size(file);
        String csrf = csrf();
        Map<String, Object> init = new LinkedHashMap<>();
        init.put("filename", displayName.replaceAll("[\\\\/:*?\"<>|]+", " ").trim() + ".mp3");
        init.put("name", displayName);
        init.put("size", size);
        init.put("mime", "audio/mpeg");
        init.put("visibility", 1);
        init.put("is_premium_only", "0");
        JsonNode started = postJson("/upload/multipart/initiate", init, csrf);
        String uploadToken = started.path("upload_token").asText("");
        long chunkSize = started.path("chunk_size").asLong(0);
        int partCount = started.path("part_count").asInt(0);
        if (uploadToken.isBlank() || chunkSize <= 0 || partCount <= 0) {
            throw new UploadException("soundfiles.eu nie rozpoczęło wysyłania: " + started);
        }

        List<Map<String, Object>> parts = new ArrayList<>();
        try (RandomAccessFile in = new RandomAccessFile(file.toFile(), "r")) {
            for (int part = 1; part <= partCount; part++) {
                long start = (part - 1) * chunkSize;
                byte[] chunk = new byte[(int) Math.min(chunkSize, size - start)];
                in.seek(start);
                in.readFully(chunk);
                parts.add(Map.of("PartNumber", part, "ETag", sendPart(uploadToken, part, chunk, csrf)));
            }
        }

        JsonNode done = postJson("/upload/multipart/complete", Map.of("upload_token", uploadToken, "parts", parts), csrf);
        String id = sharedId(done);
        if (id == null) {
            throw new UploadException("soundfiles.eu nie zwróciło linku do pliku: " + done);
        }
        generateMedia(id, csrf);
        return id;
    }

    private String sendPart(String uploadToken, int part, byte[] chunk, String csrf) throws IOException, InterruptedException {
        String boundary = "----vixa" + UUID.randomUUID();
        ByteArrayOutputStream body = new ByteArrayOutputStream(chunk.length + 512);
        field(body, boundary, "upload_token", uploadToken);
        field(body, boundary, "part_number", String.valueOf(part));
        body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"chunk\"; filename=\"chunk-" + part
                + ".bin\"\r\nContent-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(chunk);
        body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        UploadException last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            HttpResponse<String> response = http.send(xhr("/upload/multipart/part", csrf)
                    .timeout(Duration.ofMinutes(5))
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).build(), HttpResponse.BodyHandlers.ofString());
            JsonNode data = checked(response);
            String etag = data.path("etag").asText("");
            if (!etag.isBlank()) {
                return etag;
            }
            last = new UploadException("soundfiles.eu nie potwierdziło części " + part + ".");
        }
        throw last;
    }

    /** Asks soundfiles to make the cover and waveform, as its page does. Failure here does not undo the upload. */
    private void generateMedia(String id, String csrf) {
        try {
            http.send(HttpRequest.newBuilder(URI.create("https://hs3.soundfiles.eu/cover.php?file=" + id))
                    .timeout(Duration.ofSeconds(20)).header("User-Agent", "VIXA").GET().build(), HttpResponse.BodyHandlers.discarding());
            http.send(xhr("/media/" + id + "/waveform-job", csrf).POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.discarding());
        } catch (Exception ex) {
            log.info("soundfiles media generation for {} not triggered: {}", id, ex.getMessage());
        }
    }

    private String csrf() throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(xhr("/csrf-token", null).GET().build(), HttpResponse.BodyHandlers.ofString());
        String token = checked(response).path("token").asText("");
        if (token.isBlank()) {
            throw new UploadException("soundfiles.eu nie wydało tokenu CSRF.");
        }
        return token;
    }

    private JsonNode postJson(String path, Object payload, String csrf) throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(xhr(path, csrf)
                .timeout(Duration.ofMinutes(2))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload))).build(), HttpResponse.BodyHandlers.ofString());
        return checked(response);
    }

    private JsonNode checked(HttpResponse<String> response) {
        int status = response.statusCode();
        if (status == 401 || status == 419 || (status / 100 == 3 && response.headers().firstValue("location").orElse("").contains("/login"))) {
            loggedIn = false;
            throw new SessionExpired();
        }
        JsonNode data;
        try {
            data = json.readTree(response.body() == null || response.body().isBlank() ? "{}" : response.body());
        } catch (Exception ex) {
            throw new UploadException("soundfiles.eu odpowiedziało nie-JSON-em (HTTP " + status + ").");
        }
        if (status / 100 != 2) {
            String message = data.path("message").asText(data.path("error").asText(""));
            throw new UploadException("soundfiles.eu: " + (message.isBlank() ? "HTTP " + status : message));
        }
        return data;
    }

    static String sharedId(JsonNode response) {
        for (JsonNode node : List.of(response, response.path("data"), response.path("data").path("data"))) {
            String id = node.path("shared_id").asText("");
            if (ID.matcher(id).matches()) {
                return id;
            }
        }
        Matcher link = FILE_LINK.matcher(response.toString());
        return link.find() ? link.group(1) : null;
    }

    private HttpRequest get(String path) {
        return request(path).GET().build();
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(30))
                .header("User-Agent", "Mozilla/5.0 (VIXA uploader)");
    }

    private HttpRequest.Builder xhr(String path, String csrf) {
        HttpRequest.Builder builder = request(path)
                .header("Accept", "application/json")
                .header("X-Requested-With", "XMLHttpRequest");
        return csrf == null ? builder : builder.header("X-CSRF-TOKEN", csrf);
    }

    private static void field(ByteArrayOutputStream body, String boundary, String name, String value) throws IOException {
        body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value + "\r\n")
                .getBytes(StandardCharsets.UTF_8));
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    public static class UploadException extends RuntimeException {
        public UploadException(String message) {
            super(message);
        }
    }

    private static class SessionExpired extends RuntimeException {
    }
}
