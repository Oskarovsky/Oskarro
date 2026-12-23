package com.oskarro.oskarito;

import com.oskarro.oskarito.config.DataSeeder;
import com.oskarro.oskarito.track.HostDownloadSync;
import com.oskarro.oskarito.track.Track;
import com.oskarro.oskarito.track.TrackRepository;
import com.oskarro.oskarito.user.Role;
import com.oskarro.oskarito.user.RoleName;
import com.oskarro.oskarito.user.RoleRepository;
import com.oskarro.oskarito.user.User;
import com.oskarro.oskarito.user.UserRepository;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Admin bulk upload: pieces from the browser → one file → soundfiles.eu (a fake one here) → a new track. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class BulkUploadTest {

    private static final String PASSWORD = "secret-pass";
    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final List<String> calls = new CopyOnWriteArrayList<>();
    private static final List<String> initiated = new CopyOnWriteArrayList<>();
    private static final HttpServer fake = fakeSoundfiles();

    @DynamicPropertySource
    static void soundfiles(DynamicPropertyRegistry registry) {
        registry.add("oskarro.soundfiles.base", () -> "http://127.0.0.1:" + fake.getAddress().getPort());
        registry.add("oskarro.soundfiles.login", () -> "vixa");
        registry.add("oskarro.soundfiles.password", () -> "sf-pass");
        registry.add("oskarro.covers.deezer", () -> "http://127.0.0.1:" + fake.getAddress().getPort());
        registry.add("oskarro.covers.itunes", () -> "http://127.0.0.1:" + fake.getAddress().getPort());
    }

    @AfterAll
    static void stopFake() {
        fake.stop(0);
    }

    @MockitoBean
    DataSeeder dataSeeder;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired PasswordEncoder encoder;
    @Autowired UserRepository users;
    @Autowired RoleRepository roles;
    @Autowired TrackRepository tracks;
    @Autowired HostDownloadSync hostDownloads;

    @BeforeEach
    void roles() {
        for (RoleName name : RoleName.values()) {
            if (roles.findByName(name).isEmpty()) {
                Role role = new Role();
                role.setName(name);
                roles.save(role);
            }
        }
    }

    @Test
    void anMp3SentInPiecesEndsUpOnSoundfilesAndAsATrack() throws Exception {
        User admin = user(RoleName.ROLE_ADMIN);
        String auth = bearer(admin);
        byte[] mp3 = new byte[2 * 1536 * 1024 + 100];
        Arrays.fill(mp3, (byte) 7);
        mp3[0] = 'I'; mp3[1] = 'D'; mp3[2] = '3';

        JsonNode started = body(mvc.perform(post("/api/admin/uploads").header("Authorization", auth)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("fileName", "Zenek - Ona tańczy.mp3", "size", mp3.length)))));
        String id = started.get("id").asText();

        int piece = 1536 * 1024;
        for (int offset = 0; offset < mp3.length; offset += piece) {
            byte[] chunk = Arrays.copyOfRange(mp3, offset, Math.min(mp3.length, offset + piece));
            mvc.perform(put("/api/admin/uploads/" + id + "/chunk").param("offset", String.valueOf(offset))
                    .header("Authorization", auth).contentType(MediaType.APPLICATION_OCTET_STREAM).content(chunk))
                    .andExpect(status().isOk());
        }
        // A piece from the wrong place is refused, so a lost request can never corrupt the file.
        mvc.perform(put("/api/admin/uploads/" + id + "/chunk").param("offset", "0")
                .header("Authorization", auth).contentType(MediaType.APPLICATION_OCTET_STREAM).content(new byte[]{1}))
                .andExpect(status().isConflict());

        mvc.perform(post("/api/admin/uploads/" + id + "/publish").header("Authorization", auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("artist", "Zenek", "title", "Ona tańczy", "version", "Extended", "genre", "disco_polo"))))
                .andExpect(status().isOk());

        JsonNode view = null;
        for (int i = 0; i < 100; i++) {
            view = body(mvc.perform(get("/api/admin/uploads/" + id).header("Authorization", auth)));
            if (!view.get("status").asText().matches("QUEUED|UPLOADING")) {
                break;
            }
            Thread.sleep(50);
        }
        assertThat(view.get("status").asText()).as(view.toString()).isEqualTo("DONE");
        Track track = tracks.findById(view.get("trackId").asInt()).orElseThrow();
        assertThat(track.getUrl()).isEqualTo("https://soundfiles.eu/AbCdEf123456/file");
        assertThat(track.getArtist()).isEqualTo("Zenek");
        assertThat(track.getVersion()).isEqualTo("Extended");
        assertThat(track.getGenre()).isEqualTo("DISCO_POLO");
        assertThat(track.getAuthor().getId()).isEqualTo(admin.getId());
        assertThat(calls).contains("POST /login", "POST /upload/multipart/initiate", "POST /upload/multipart/part",
                "POST /upload/multipart/complete");
        assertThat(calls.stream().filter("POST /upload/multipart/part"::equals).count()).isEqualTo(2);
        // On soundfiles the file carries the track name and the site's mark.
        assertThat(initiated.get(initiated.size() - 1))
                .contains("\"filename\":\"Zenek - Ona tańczy (Extended) [oskarro.com].mp3\"")
                .contains("\"name\":\"Zenek - Ona tańczy (Extended) [oskarro.com]\"");
        // The matching release artwork became the cover.
        assertThat(view.get("cover").asText()).isEqualTo("DEEZER");
        mvc.perform(get("/api/tracks/" + track.getId() + "/cover")).andExpect(status().isOk());

        // soundfiles' own download counter shows up on the track after the hourly sync.
        hostDownloads.syncAll();
        JsonNode page = body(mvc.perform(get("/api/tracks/id/" + track.getId())));
        assertThat(page.get("downloads").asInt()).isEqualTo(42);
        assertThat(page.has("hostDownloads")).isFalse();
    }

    @Test
    void onlyAdminsMayUploadAndOnlyMp3Files() throws Exception {
        String start = json.writeValueAsString(Map.of("fileName", "a.mp3", "size", 10));
        mvc.perform(post("/api/admin/uploads").contentType(MediaType.APPLICATION_JSON).content(start))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/admin/uploads").header("Authorization", bearer(user(RoleName.ROLE_USER)))
                .contentType(MediaType.APPLICATION_JSON).content(start)).andExpect(status().isForbidden());
        mvc.perform(post("/api/admin/uploads").header("Authorization", bearer(user(RoleName.ROLE_ADMIN)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("fileName", "skrypt.exe", "size", 10))))
                .andExpect(status().isBadRequest());
    }

    /** Plays soundfiles.eu's upload endpoints: login form, CSRF, initiate (2 MB parts), part, complete. */
    private static HttpServer fakeSoundfiles() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                String call = exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath();
                calls.add(call);
                byte[] request = exchange.getRequestBody().readAllBytes();
                if (call.equals("POST /upload/multipart/initiate")) {
                    initiated.add(new String(request, StandardCharsets.UTF_8));
                }
                switch (call) {
                    case "GET /login" -> reply(exchange, 200, "<input type=\"hidden\" name=\"_token\" value=\"form-token\">");
                    case "POST /login" -> {
                        exchange.getResponseHeaders().add("Set-Cookie", "soundfiles_session=abc; Path=/");
                        exchange.getResponseHeaders().add("Location", "/");
                        reply(exchange, 302, "");
                    }
                    case "GET /csrf-token" -> reply(exchange, 200, "{\"token\":\"xhr-token\"}");
                    case "POST /upload/multipart/initiate" -> reply(exchange, 200,
                            "{\"upload_token\":\"up-1\",\"chunk_size\":" + (2 * 1024 * 1024) + ",\"part_count\":2}");
                    case "POST /upload/multipart/part" -> reply(exchange, 200, "{\"etag\":\"\\\"e" + SEQ.incrementAndGet() + "\\\"\"}");
                    case "POST /upload/multipart/complete" -> reply(exchange, 200,
                            "{\"success\":true,\"file_url\":\"https://soundfiles.eu/AbCdEf123456/file\"}");
                    case "GET /search" -> reply(exchange, 200, "{\"data\":[{\"title\":\"Inny numer\",\"artist\":{\"name\":\"Ktoś\"},"
                            + "\"album\":{\"cover_xl\":\"http://127.0.0.1:" + exchange.getLocalAddress().getPort() + "/zly.jpg\"}},"
                            + "{\"title\":\"Ona Tańczy (Radio Edit)\",\"artist\":{\"name\":\"Zenek\"},"
                            + "\"album\":{\"cover_xl\":\"http://127.0.0.1:" + exchange.getLocalAddress().getPort() + "/okladka.png\"}}]}");
                    case "GET /okladka.png" -> replyBytes(exchange, png());
                    case "GET /json/AbCdEf123456" -> reply(exchange, 200, "{\"hash\":\"AbCdEf123456\",\"downloads\":42}");
                    default -> reply(exchange, 200, "{}");
                }
            });
            server.start();
            return server;
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static byte[] png() throws IOException {
        java.awt.image.BufferedImage image = new java.awt.image.BufferedImage(400, 300, java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    private static void replyBytes(HttpExchange exchange, byte[] bytes) throws IOException {
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }

    private JsonNode body(org.springframework.test.web.servlet.ResultActions result) throws Exception {
        return json.readTree(result.andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private User user(RoleName role) {
        String name = "bu" + SEQ.incrementAndGet();
        return users.save(User.builder()
                .username(name)
                .email(name + "@example.com")
                .password(encoder.encode(PASSWORD))
                .activated(true)
                .roles(new HashSet<>(Set.of(roles.findByName(role).orElseThrow())))
                .build());
    }

    private String bearer(User user) throws Exception {
        String body = mvc.perform(post("/api/auth/signin").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("username", user.getUsername(), "password", PASSWORD))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return "Bearer " + json.readTree(body).get("accessToken").asText();
    }
}
