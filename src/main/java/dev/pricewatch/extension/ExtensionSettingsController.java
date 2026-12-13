package dev.pricewatch.extension;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Instant;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** The app's own side of connecting a browser. The extension's key doesn't open these. */
@RestController
@RequestMapping("/extension")
class ExtensionSettingsController {

    /** @param lastUsedAt when a connected browser last talked to the app; null if never */
    record Connection(long browsers, Instant lastUsedAt) {
    }

    private final ExtensionLinks links;
    private final ExtensionFolder folder;

    ExtensionSettingsController(ExtensionLinks links, ExtensionFolder folder) {
        this.folder = folder;
        this.links = links;
    }

    @GetMapping
    Connection connection() {
        return new Connection(links.count(), links.lastUsed().orElse(null));
    }

    /** Puts the extension in a folder and shows it, for the person to give to their browser. */
    @PostMapping("/folder")
    ExtensionFolder.Shown folder() {
        try {
            return folder.show();
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Couldn't write the extension's folder. Is the disk full?", e);
        }
    }

    @PostMapping("/code")
    ExtensionLinks.Code code(HttpServletRequest req) {
        return links.newCode(ExtensionLinks.portDigit(req.getLocalPort()).orElseThrow(() -> new ResponseStatusException(
                HttpStatus.CONFLICT, "The extension looks for Price Watch on ports 47810 to 47814 and 8080, and this copy is on "
                        + req.getLocalPort() + ".")));
    }

    @DeleteMapping
    ResponseEntity<Void> disconnect() {
        links.disconnectAll();
        return ResponseEntity.noContent().build();
    }
}
