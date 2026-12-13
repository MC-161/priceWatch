package dev.pricewatch.extension;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExtensionFolderTest {

    @TempDir
    Path temp;

    @Test
    void itHoldsExactlyTheExtension() throws IOException {
        Path folder = temp.resolve("Price Watch extension");
        new ExtensionFolder(folder).write();
        assertThat(files(folder)).isEqualTo(files(Path.of("extension"))).contains("manifest.json", "icons/128.png");
        for (String f : files(folder)) {
            assertThat(folder.resolve(f)).as(f).hasSameBinaryContentAs(Path.of("extension", f));
        }
    }

    @Test
    void anUpdateReplacesOldFilesButNeverCreatesAFolderNobodyAskedFor() throws IOException {
        Path folder = temp.resolve("x");
        var extension = new ExtensionFolder(folder);
        extension.refresh();
        assertThat(folder).doesNotExist();

        extension.write();
        Files.writeString(folder.resolve("api.js"), "old version");
        extension.refresh();
        assertThat(folder.resolve("api.js")).hasSameBinaryContentAs(Path.of("extension/api.js"));
    }

    private static List<String> files(Path root) throws IOException {
        try (Stream<Path> all = Files.walk(root)) {
            return all.filter(Files::isRegularFile).filter(p -> !p.endsWith(".DS_Store"))
                    .map(p -> root.relativize(p).toString()).sorted().toList();
        }
    }
}
