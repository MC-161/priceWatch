package dev.pricewatch.poll;

import dev.pricewatch.PriceWatchProperties;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;
import org.springframework.stereotype.Component;

/**
 * Stops the server being used to reach places only it can reach (SSRF). Anyone who can add a
 * target or press "Find price" chooses a URL that this server then fetches; without this check
 * that could be {@code http://169.254.169.254/} (cloud credentials), {@code http://localhost:5432}
 * or a router's admin page.
 *
 * <p>Checked when a target is created or previewed, and again before every fetch and every
 * redirect hop, because a public site can redirect to a private address, and DNS can change after
 * a target was added.
 *
 * <p>Known gap: the address is resolved here and then resolved again by the HTTP client, so a DNS
 * server that answers differently a millisecond later (DNS rebinding) can still get through.
 * Closing that means connecting to the checked address itself, which this doesn't do.
 *
 * <p>{@code pricewatch.http.allow-private-addresses=true} turns the address check off, for tests
 * whose stub sites run on 127.0.0.1. Never in production.
 */
@Component
public class UrlGuard {

    /** Why a URL was refused, worded for the person who typed it. */
    public static class BlockedUrlException extends Exception {
        public BlockedUrlException(String message) {
            super(message);
        }
    }

    /** The name couldn't be looked up: a typo, or this computer is offline. Not a refusal. */
    public static class UnknownSiteException extends BlockedUrlException {
        UnknownSiteException(String host) {
            super("Couldn't find a site called " + host + ".");
        }
    }

    private final boolean allowPrivate;

    public UrlGuard(PriceWatchProperties props) {
        this.allowPrivate = props.http().allowPrivateAddresses();
    }

    public void check(String url) throws BlockedUrlException {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new BlockedUrlException("That isn't a valid web address.");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new BlockedUrlException("Only http and https addresses can be watched.");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new BlockedUrlException("That address has no site name in it.");
        }
        if (uri.getRawUserInfo() != null) {
            throw new BlockedUrlException("Addresses with a username or password in them aren't allowed.");
        }
        if (allowPrivate) {
            return;
        }
        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(uri.getHost());
        } catch (UnknownHostException e) {
            throw new UnknownSiteException(uri.getHost());
        }
        for (InetAddress a : addresses) {
            if (isInternal(a)) {
                throw new BlockedUrlException(uri.getHost() + " points to a private or internal address, which isn't allowed.");
            }
        }
    }

    /** A picture's address, or null if it points somewhere private: a shop chooses it, and your browser loads it. */
    public String safePicture(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        try {
            check(url.strip());
            return url.strip();
        } catch (BlockedUrlException e) {
            return null;
        }
    }

    static boolean isInternal(InetAddress a) {
        if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress()
                || a.isSiteLocalAddress() || a.isMulticastAddress()) {
            return true;
        }
        byte[] b = a.getAddress();
        if (a instanceof Inet4Address) {
            int first = b[0] & 0xff;
            int second = b[1] & 0xff;
            return first == 0                                   // "this network"
                    || (first == 100 && second >= 64 && second <= 127) // carrier-grade NAT
                    || (first == 192 && second == 0 && (b[2] & 0xff) == 0) // IETF protocol assignments
                    || first >= 240;                            // reserved and broadcast
        }
        if (a instanceof Inet6Address) {
            int first = b[0] & 0xff;
            boolean uniqueLocal = (first & 0xfe) == 0xfc;       // fc00::/7
            boolean mappedV4 = isZero(b, 0, 10) && (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff;
            if (mappedV4) {
                try {
                    return isInternal(InetAddress.getByAddress(new byte[] {b[12], b[13], b[14], b[15]}));
                } catch (UnknownHostException impossible) {
                    return true;
                }
            }
            return uniqueLocal;
        }
        return true;
    }

    private static boolean isZero(byte[] b, int from, int to) {
        for (int i = from; i < to; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return true;
    }
}
