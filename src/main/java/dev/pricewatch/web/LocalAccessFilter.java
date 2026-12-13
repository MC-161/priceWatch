package dev.pricewatch.web;

import dev.pricewatch.PriceWatchProperties;
import dev.pricewatch.extension.ExtensionApiController;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;
import tools.jackson.databind.ObjectMapper;

/**
 * Who may use this API. There's no login, because it's a single-user app on your own computer, but
 * "only listening on 127.0.0.1" isn't enough on its own: any web page open in your browser can send
 * requests to 127.0.0.1. Three checks close that:
 *
 * <ol>
 *   <li><b>Host.</b> Only localhost, 127.0.0.1, [::1] or a configured name. A page on evil.example
 *       that points its own domain at 127.0.0.1 (DNS rebinding) sends {@code Host: evil.example}
 *       and is refused.
 *   <li><b>Cross-site writes.</b> A POST, PATCH or DELETE that the browser marks as coming from
 *       another site ({@code Sec-Fetch-Site}), or whose {@code Origin} isn't this server, is refused.
 *       Without this, any page could add or delete your targets with a plain form submission.
 *   <li><b>Desktop token.</b> In the desktop app the API also needs the secret the app made at
 *       launch, as a cookie (set once by {@code /desktop/session}) or a header. Then even other
 *       programs on this computer can't use it.
 * </ol>
 *
 * <p>The browser extension is the one exception to the last two. It isn't a web page: the browser
 * itself sets its {@code Origin} to {@code chrome-extension://…}, which no page can do. Such a request
 * may reach {@code /extension/api} only, and there it needs the key that browser was given when the
 * person connected it (see ExtensionApiController).
 *
 * Pages, styles and the health check stay open: they don't change or reveal anything. Everything
 * else needs the token, decided on the path Spring itself routes by (decoded, with {@code ;params}
 * removed). An earlier version listed the API paths instead and checked the raw path, so
 * {@code /%74argets} and {@code /desktop;x/summary} reached the API without a token.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
class LocalAccessFilter extends OncePerRequestFilter {

    static final String COOKIE = "pw_session";
    static final String HEADER = "X-PriceWatch-Token";
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");

    /**
     * What a page of this app may load. Pictures come from shops, so any https address, but never
     * plain http: a picture at http://127.0.0.1:another-port would carry this app's cookie to whatever
     * listens there, because cookies ignore ports. frame-ancestors stops another site showing the app
     * in an invisible frame and borrowing your clicks.
     */
    private static final String CONTENT_POLICY = "default-src 'self'; img-src 'self' https: data:; "
            + "style-src 'self' 'unsafe-inline'; object-src 'none'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'";

    private final Set<String> allowedHosts = new HashSet<>(Set.of("localhost", "127.0.0.1", "::1"));
    private final PriceWatchProperties.Desktop desktop;
    private final ObjectMapper json;

    LocalAccessFilter(PriceWatchProperties props, ObjectMapper json) {
        props.web().allowedHosts().forEach(h -> allowedHosts.add(normalise(h)));
        this.desktop = props.desktop();
        this.json = json;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        res.setHeader("Content-Security-Policy", CONTENT_POLICY);
        res.setHeader("X-Frame-Options", "DENY");
        res.setHeader("X-Content-Type-Options", "nosniff");
        // The server's own reading of the Host header (Tomcat parses brackets and ports).
        String host = normalise(req.getServerName());
        if (host == null || !allowedHosts.contains(host)) {
            refuse(res, HttpStatus.FORBIDDEN, "This server only answers to its own address.");
            return;
        }
        if (PATHS.getLookupPathForRequest(req).startsWith(ExtensionApiController.PATH + "/")) {
            if (!fromExtension(req)) {
                refuse(res, HttpStatus.FORBIDDEN, "Only the Price Watch browser extension can use this.");
                return;
            }
            chain.doFilter(req, res);
            return;
        }
        if (!SAFE_METHODS.contains(req.getMethod()) && crossSite(req)) {
            refuse(res, HttpStatus.FORBIDDEN, "Requests from other websites aren't allowed.");
            return;
        }
        if (desktop.tokenRequired()) {
            String path = PATHS.getLookupPathForRequest(req);
            if (path.equals("/desktop/session")) {
                startSession(req, res);
                return;
            }
            if (!isOpen(path) && !hasToken(req)) {
                refuse(res, HttpStatus.UNAUTHORIZED, "Open Price Watch from the desktop app.");
                return;
            }
        }
        chain.doFilter(req, res);
    }

    /** Decodes %xx, drops ;params and collapses //, as Spring's handler mapping does. */
    private static final UrlPathHelper PATHS = new UrlPathHelper();

    static {
        PATHS.setUrlDecode(true);
        PATHS.setRemoveSemicolonContent(true);
    }

    private static final Set<String> OPEN_PAGES = Set.of("/", "/add", "/status", "/setup", "/setup.html", "/index.html", "/add.html",
            "/watch.html", "/status.html", "/favicon.svg", "/actuator/health", "/error", "/desktop/ready");

    /**
     * The only paths that need no token: pages and assets, which are the same for everyone and change
     * nothing. Anything not listed, including any API path added later, needs the token.
     */
    static boolean isOpen(String path) {
        return OPEN_PAGES.contains(path)
                || path.matches("/watch/\\d+")
                || (path.startsWith("/css/") || path.startsWith("/js/")) && !path.contains("..");
    }

    /**
     * The desktop app opens {@code /desktop/session?token=…} once. The cookie it gets is HttpOnly
     * (page scripts can't read it) and SameSite=Strict (no other site's request carries it).
     */
    private void startSession(HttpServletRequest req, HttpServletResponse res) throws IOException {
        if (!matches(req.getParameter("token"))) {
            refuse(res, HttpStatus.UNAUTHORIZED, "Open Price Watch from the desktop app.");
            return;
        }
        res.addHeader("Set-Cookie", COOKIE + "=" + desktop.token() + "; Path=/; HttpOnly; SameSite=Strict");
        res.setHeader("Cache-Control", "no-store");
        res.sendRedirect("/");
    }

    private boolean hasToken(HttpServletRequest req) {
        if (matches(req.getHeader(HEADER))) {
            return true;
        }
        Cookie[] cookies = req.getCookies();
        if (cookies != null) {
            for (Cookie c : cookies) {
                if (COOKIE.equals(c.getName()) && matches(c.getValue())) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Constant time, so the token can't be guessed a character at a time from response timings. */
    private boolean matches(String candidate) {
        return candidate != null && MessageDigest.isEqual(
                candidate.getBytes(StandardCharsets.UTF_8), desktop.token().getBytes(StandardCharsets.UTF_8));
    }

    private static boolean fromExtension(HttpServletRequest req) {
        String origin = req.getHeader("Origin");
        return origin != null && origin.startsWith("chrome-extension://");
    }

    private boolean crossSite(HttpServletRequest req) {
        String site = req.getHeader("Sec-Fetch-Site");
        if (site != null) {
            return !site.equals("same-origin") && !site.equals("none");
        }
        String origin = req.getHeader("Origin");
        if (origin == null || origin.equals("null")) {
            return origin != null; // "null" is an opaque origin, such as a sandboxed frame
        }
        try {
            URI o = URI.create(origin);
            int port = o.getPort() != -1 ? o.getPort() : "https".equalsIgnoreCase(o.getScheme()) ? 443 : 80;
            boolean sameHost = normalise(o.getHost()) != null && normalise(o.getHost()).equals(normalise(req.getServerName()));
            return !sameHost || port != req.getServerPort();
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    /** Lower case, without IPv6 brackets: "[::1]" and "::1" are the same host. */
    static String normalise(String host) {
        if (host == null || host.isBlank()) {
            return null;
        }
        String h = host.trim().toLowerCase(Locale.ROOT);
        return h.startsWith("[") && h.endsWith("]") ? h.substring(1, h.length() - 1) : h;
    }

    private void refuse(HttpServletResponse res, HttpStatus status, String detail) throws IOException {
        res.setStatus(status.value());
        res.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        ProblemDetail p = ProblemDetail.forStatusAndDetail(status, detail);
        json.writeValue(res.getOutputStream(), Map.of("status", p.getStatus(), "title", status.getReasonPhrase(), "detail", detail));
    }
}
