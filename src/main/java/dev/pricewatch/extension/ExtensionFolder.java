package dev.pricewatch.extension;

import dev.pricewatch.PriceWatchProperties;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

/**
 * The browser extension as a folder on this computer. Browsers load an extension that isn't from
 * their store from a folder, and keep reading it from there, so it needs a place that stays put: the
 * app carries the files and writes them next to its own data.
 */
@Component
class ExtensionFolder {

    private static final Logger log = LoggerFactory.getLogger(ExtensionFolder.class);
    static final String NAME = "Price Watch extension";
    private static final String INSIDE_JAR = "/browser-extension/";

    /** @param shown whether the computer's file manager was opened on it */
    record Shown(String path, boolean shown) {
    }

    private final Path folder;

    @Autowired
    ExtensionFolder(PriceWatchProperties props) {
        this(home(props.desktop().dataDir()).resolve(NAME));
    }

    ExtensionFolder(Path folder) {
        this.folder = folder;
    }

    private static Path home(String dataDir) {
        Path own = dataDir == null || dataDir.isBlank() ? null : Path.of(dataDir).toAbsolutePath().getParent();
        return own != null ? own : Path.of(System.getProperty("user.home"), ".pricewatch");
    }

    /** After an update the folder gets the new version, which the browser picks up when it next starts. */
    @EventListener(ApplicationReadyEvent.class)
    void refresh() {
        if (Files.isDirectory(folder)) {
            try {
                write();
            } catch (IOException e) {
                log.warn("couldn't update the browser extension in {}", folder, e);
            }
        }
    }

    Shown show() throws IOException {
        write();
        return new Shown(folder.toString(), open(folder));
    }

    void write() throws IOException {
        for (Resource file : new PathMatchingResourcePatternResolver().getResources("classpath:" + INSIDE_JAR + "**/*")) {
            String address = file.getURL().toString();
            if (address.endsWith("/") || !file.isReadable()) {
                continue; // a directory
            }
            Path to = folder.resolve(address.substring(address.lastIndexOf(INSIDE_JAR) + INSIDE_JAR.length()));
            Files.createDirectories(to.getParent());
            try (InputStream in = file.getInputStream()) {
                Files.copy(in, to, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    /** Opens the file manager with the folder itself selected, ready to drag. */
    private static boolean open(Path folder) {
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        List<String> command = os.contains("mac") ? List.of("open", "-R", folder.toString())
                : os.contains("win") ? List.of("explorer.exe", "/select," + folder)
                : List.of("xdg-open", folder.getParent().toString());
        try {
            new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            return true;
        } catch (IOException e) {
            log.info("no file manager to open {}: {}", folder, e.getMessage());
            return false;
        }
    }
}
