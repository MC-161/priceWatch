package dev.pricewatch.desktop;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.pricewatch.PriceWatchProperties;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * The desktop app's database: a real PostgreSQL server, started and stopped by the app, with its
 * files in the app's own data folder. Not SQLite or H2, because claiming relies on Postgres itself
 * (FOR UPDATE SKIP LOCKED, partial indexes, CHECK constraints), so the desktop app runs exactly the
 * same SQL as a multi-instance server. The only difference is who starts the database.
 *
 * <p>The embedding library is built for tests, so three of its defaults are changed here (all found
 * in review):
 * <ul>
 *   <li><b>Password.</b> It trusts every connection from this machine, so any program or other user on
 *       the Mac could read and change the database. A random password is made on first launch, kept
 *       in a file only you can read, and the access rules switch to password-only.
 *   <li><b>Crash safety.</b> It turns off fsync for speed, which on a laptop can corrupt the whole
 *       database after a power cut. Both fsync and synchronous commit are turned back on.
 *   <li><b>Leftovers.</b> If the app was killed, its Postgres can outlive it and lock the data folder.
 *       Before starting, a leftover server for this folder is stopped.
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
@Profile("desktop")
class EmbeddedDatabaseConfig {

    private static final Logger log = LoggerFactory.getLogger(EmbeddedDatabaseConfig.class);
    private static final String HBA = """
            # Written by Price Watch: password-only, for this machine only.
            local all all scram-sha-256
            host  all all 127.0.0.1/32 scram-sha-256
            host  all all ::1/128      scram-sha-256
            """;

    @Bean(destroyMethod = "close")
    EmbeddedPostgres embeddedPostgres(PriceWatchProperties props) throws IOException {
        Path dir = dataDir(props);
        Files.createDirectories(dir.getParent());
        stopLeftoverServer(dir);
        String password = password(dir.resolveSibling("db-password"));

        log.info("starting embedded PostgreSQL with data in {}", dir);
        EmbeddedPostgres pg = EmbeddedPostgres.builder()
                .setDataDirectory(dir)
                .setCleanDataDirectory(false) // keep your watchlist between launches
                .setServerConfig("fsync", "on")
                .setServerConfig("synchronous_commit", "on")
                .setServerConfig("full_page_writes", "on")
                .setConnectConfig("password", password) // the library's own readiness check signs in too
                .setPGStartupWait(Duration.ofSeconds(30))
                .start();
        requirePassword(pg, dir, password);
        return pg;
    }

    @Bean(destroyMethod = "close")
    DataSource dataSource(EmbeddedPostgres pg, PriceWatchProperties props) throws IOException {
        HikariConfig c = new HikariConfig();
        c.setJdbcUrl(pg.getJdbcUrl("postgres", "postgres"));
        c.setPassword(Files.readString(dataDir(props).resolveSibling("db-password")).strip());
        c.setMaximumPoolSize(12);
        c.setPoolName("embedded");
        return new HikariDataSource(c);
    }

    private static Path dataDir(PriceWatchProperties props) {
        String configured = props.desktop().dataDir();
        return configured == null || configured.isBlank()
                ? Path.of(System.getProperty("user.home"), ".pricewatch", "db")
                : Path.of(configured);
    }

    /** The database password, made once: 256 random bits, readable only by you. */
    private static String password(Path file) throws IOException {
        if (Files.exists(file)) {
            return Files.readString(file, StandardCharsets.UTF_8).strip();
        }
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        String pw = HexFormat.of().formatHex(bytes);
        Files.writeString(file, pw, StandardCharsets.UTF_8);
        restrict(file);
        return pw;
    }

    /**
     * On the first start the cluster was just created with "trust" rules. Set the password and switch
     * the rules to password-only, then reload. Every later start reads the password-only rules.
     */
    private static void requirePassword(EmbeddedPostgres pg, Path dir, String password) throws IOException {
        Path hba = dir.resolve("pg_hba.conf");
        if (Files.readString(hba).contains("Written by Price Watch")) {
            return;
        }
        try (Connection c = pg.getPostgresDatabase().getConnection(); Statement st = c.createStatement()) {
            st.execute("ALTER ROLE postgres PASSWORD '" + password + "'"); // hex only: nothing to escape
            Files.writeString(hba, HBA, StandardCharsets.UTF_8);
            st.execute("SELECT pg_reload_conf()");
        } catch (SQLException e) {
            throw new IOException("Couldn't set the database password", e);
        }
        log.info("embedded PostgreSQL now requires a password");
    }

    /**
     * A Postgres still running on this data folder (its pid is the first line of postmaster.pid) is
     * from a session that was killed. Ask it to stop, then insist.
     */
    private static void stopLeftoverServer(Path dir) {
        Path pidFile = dir.resolve("postmaster.pid");
        if (!Files.exists(pidFile)) {
            return;
        }
        Optional<ProcessHandle> leftover;
        try {
            List<String> lines = Files.readAllLines(pidFile);
            leftover = lines.isEmpty() ? Optional.empty() : ProcessHandle.of(Long.parseLong(lines.getFirst().strip()));
        } catch (IOException | NumberFormatException e) {
            return; // unreadable or stale: Postgres handles a stale pid file itself
        }
        leftover.filter(ProcessHandle::isAlive)
                .filter(p -> p.info().command().map(cmd -> cmd.endsWith("postgres")).orElse(false))
                .ifPresent(p -> {
                    log.warn("stopping a PostgreSQL left over from an earlier session (pid {})", p.pid());
                    p.destroy(); // SIGTERM: Postgres's "smart" shutdown
                    try {
                        p.onExit().get(10, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (Exception timedOut) {
                        p.destroyForcibly();
                    }
                });
    }

    private static void restrict(Path file) {
        try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException notPosix) {
            // Windows: the file is in the user's own profile folder, which other users can't read
        }
    }
}
