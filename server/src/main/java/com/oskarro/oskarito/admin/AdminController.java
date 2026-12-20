package com.oskarro.oskarito.admin;

import com.oskarro.oskarito.admin.AdminViews.*;
import com.oskarro.oskarito.report.ReportService;
import com.oskarro.oskarito.track.CoverFinder;
import com.oskarro.oskarito.track.TrackRepository;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** Admin panel API. Access is limited to ROLE_ADMIN in WebSecurityConfig. */
@RestController
@RequestMapping("/api/admin")
public class AdminController {

    private final AdminService admin;
    private final ReportService reports;
    private final CoverFinder covers;
    private final TrackRepository tracks;

    public AdminController(AdminService admin, ReportService reports, CoverFinder covers, TrackRepository tracks) {
        this.admin = admin;
        this.reports = reports;
        this.covers = covers;
        this.tracks = tracks;
    }

    @GetMapping("/reports")
    List<ReportService.ReportView> reports(@RequestParam(defaultValue = "OPEN") String status) {
        return reports.list(status);
    }

    @PatchMapping("/reports/{id}")
    ReportService.ReportView resolveReport(@PathVariable Long id, @RequestBody Map<String, String> body,
                                           java.security.Principal principal) {
        return reports.resolve(id, body.get("status"), body.get("resolution"), principal.getName());
    }

    @GetMapping("/overview")
    Overview overview() {
        return admin.overview();
    }

    @GetMapping("/users")
    Page<UserRow> users(@RequestParam(defaultValue = "") String q,
                        @RequestParam(defaultValue = "all") String filter,
                        @RequestParam(defaultValue = "new") String sort,
                        @RequestParam(defaultValue = "0") int page,
                        @RequestParam(defaultValue = "25") int size) {
        return admin.users(q, filter, sort, page, size);
    }

    @GetMapping("/users/{id}")
    UserDetail user(@PathVariable Integer id) {
        return admin.user(id);
    }

    @PatchMapping("/users/{id}")
    UserDetail changeUser(@PathVariable Integer id, @RequestBody UserChange change) {
        return admin.changeUser(id, change);
    }

    @GetMapping("/tracks")
    Page<TrackRow> tracks(@RequestParam(defaultValue = "") String q,
                          @RequestParam(defaultValue = "") String genre,
                          @RequestParam(defaultValue = "0") int page,
                          @RequestParam(defaultValue = "25") int size) {
        return admin.tracks(q, genre, page, size);
    }

    @PutMapping("/tracks/{id}")
    TrackRow changeTrack(@PathVariable Integer id, @RequestBody TrackChange change) {
        return admin.changeTrack(id, change);
    }

    /** Replaces the cover with the release artwork found online (or a drawn one). */
    @PostMapping("/tracks/{id}/auto-cover")
    Map<String, String> autoCover(@PathVariable Integer id) {
        CoverFinder.Found found = covers.apply(tracks.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Nie ma takiego utworu")));
        if (found == null) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Nie udało się przygotować okładki");
        }
        return Map.of("source", found.source().name(), "matched", found.matched() == null ? "" : found.matched());
    }

    @DeleteMapping("/tracks/{id}")
    void deleteTrack(@PathVariable Integer id) {
        admin.deleteTrack(id);
    }

    @GetMapping("/comments")
    Page<CommentRow> comments(@RequestParam(defaultValue = "") String q,
                              @RequestParam(defaultValue = "0") int page,
                              @RequestParam(defaultValue = "25") int size) {
        return admin.comments(q, page, size);
    }

    @PutMapping("/comments/{id}")
    CommentRow changeComment(@PathVariable Integer id, @RequestBody CommentChange change) {
        return admin.changeComment(id, change);
    }

    @DeleteMapping("/comments/{id}")
    void deleteComment(@PathVariable Integer id) {
        admin.deleteComment(id);
    }

    @GetMapping("/activity")
    Page<Event> activity(@RequestParam(defaultValue = "all") String type,
                         @RequestParam(defaultValue = "0") int page,
                         @RequestParam(defaultValue = "30") int size) {
        return admin.activity(type, page, size);
    }

    @GetMapping("/audit")
    Page<AuditRow> audit(@RequestParam(defaultValue = "0") int page,
                         @RequestParam(defaultValue = "30") int size) {
        return admin.auditLog(page, size);
    }
}
