package com.oskarro.oskarito.admin;

import com.oskarro.oskarito.admin.BulkUploadService.Publish;
import com.oskarro.oskarito.admin.BulkUploadService.UploadView;
import com.oskarro.oskarito.user.User;
import com.oskarro.oskarito.user.UserRepository;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.security.Principal;
import java.util.List;
import java.util.Map;

/** Admin bulk mp3 upload to soundfiles.eu. Access is limited to ROLE_ADMIN by the /api/admin/** rule. */
@RestController
@RequestMapping("/api/admin/uploads")
public class BulkUploadController {

    private final BulkUploadService uploads;
    private final UserRepository users;

    public BulkUploadController(BulkUploadService uploads, UserRepository users) {
        this.uploads = uploads;
        this.users = users;
    }

    @GetMapping("/settings")
    Map<String, Object> settings() {
        return uploads.settings();
    }

    @GetMapping
    List<UploadView> recent() {
        return uploads.recent();
    }

    @PostMapping
    UploadView start(@RequestBody Map<String, Object> body, Principal principal) {
        User owner = users.findByUsername(principal.getName())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Login required"));
        Object size = body.get("size");
        return uploads.start(String.valueOf(body.get("fileName")), size instanceof Number n ? n.longValue() : -1, owner);
    }

    @PutMapping(value = "/{id}/chunk")
    UploadView chunk(@PathVariable String id, @RequestParam long offset, HttpServletRequest request) throws IOException {
        return uploads.chunk(id, offset, request.getInputStream());
    }

    @PostMapping("/{id}/publish")
    UploadView publish(@PathVariable String id, @RequestBody Publish meta) {
        return uploads.publish(id, meta);
    }

    @GetMapping("/{id}")
    UploadView get(@PathVariable String id) {
        return uploads.get(id);
    }
}
