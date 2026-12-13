package dev.pricewatch.extension;

import dev.pricewatch.price.BigChange;
import dev.pricewatch.target.TargetController;
import dev.pricewatch.target.TargetController.CreateManualTarget;
import dev.pricewatch.target.TargetService;
import dev.pricewatch.target.TargetViews;
import dev.pricewatch.target.TargetViews.TargetView;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Everything the browser extension can do, and nothing more: recognise a product page, add it, and
 * save the price shown on it. It can't list, change or delete products.
 *
 * <p>LocalAccessFilter only lets requests made by a browser extension in here. Each method then
 * checks this browser's own key itself, so the key is still needed if the filter is ever wrong.
 */
@RestController
@RequestMapping(ExtensionApiController.PATH)
public class ExtensionApiController {

    public static final String PATH = "/extension/api";
    static final String HEADER = "X-PriceWatch-Extension";
    /** Reopening a page doesn't need another identical point on the chart. */
    static final Duration SAME_PRICE_WITHIN = Duration.ofMinutes(10);

    record Hello(@NotNull @Pattern(regexp = "[0-9a-f]{32}") String nonce) {
    }

    record Code(@NotBlank @Size(max = 20) String code) {
    }

    record Page(@NotBlank @Size(max = 4096) @Pattern(regexp = "https?://.+") String url) {
    }

    /** @param confirmed the person has looked at this price and says it's right */
    record SeenPrice(
            @NotBlank @Size(max = 4096) @Pattern(regexp = "https?://.+") String url,
            @NotNull(message = "Enter the price on the page now")
            @DecimalMin(value = "0", inclusive = false, message = "The price must be more than zero")
            @Digits(integer = 15, fraction = 4, message = "Use at most 4 decimal places") BigDecimal price,
            @NotBlank @Pattern(regexp = "[A-Z]{3}", message = "Use a three-letter currency code, such as GBP") String currency,
            boolean confirmed) {
    }

    record Product(long id, String name, String currency, BigDecimal price, Instant priceAt, BigDecimal threshold,
                   boolean manual, boolean atYourPrice) {
        static Product of(TargetView t) {
            return new Product(t.id(), t.name(), t.currency(), t.lastPrice(), t.lastPriceAt(), t.threshold(), t.manual(),
                    t.lastPrice() != null && t.lastPrice().compareTo(t.threshold()) <= 0);
        }
    }

    /** @param product null when this page isn't on the watchlist */
    record Found(Product product) {
    }

    /** @param saved false when the same price was saved moments ago */
    record Saved(boolean saved, Product product) {
    }

    private final ExtensionLinks links;
    private final TargetViews views;
    private final TargetService service;
    private final TargetController targets;

    ExtensionApiController(ExtensionLinks links, TargetViews views, TargetService service, TargetController targets) {
        this.links = links;
        this.views = views;
        this.service = service;
        this.targets = targets;
    }

    /** Proves this is the app the browser was connected to, before the extension sends its key. */
    @PostMapping("/hello")
    Map<String, Object> hello(@Valid @RequestBody Hello req, HttpServletRequest http) {
        return Map.of("app", "price-watch", "proofs", links.proofs(req.nonce(), http.getLocalPort()));
    }

    @PostMapping("/connect")
    Map<String, String> connect(@Valid @RequestBody Code req) {
        return links.connect(req.code().replaceAll("\\s", "")).map(token -> Map.of("token", token))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN,
                        "That code didn't work. Get a new one from the Status page in Price Watch."));
    }

    @PostMapping("/lookup")
    Found lookup(@RequestHeader(name = HEADER, required = false) String key, @Valid @RequestBody Page req) {
        requireConnected(key);
        return new Found(matching(req.url()).stream().findFirst().map(Product::of).orElse(null));
    }

    @PostMapping("/products")
    ResponseEntity<Product> add(@RequestHeader(name = HEADER, required = false) String key,
            @Valid @RequestBody CreateManualTarget req) {
        requireConnected(key);
        if (!matching(req.url()).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This page is already on your watchlist.");
        }
        long id = targets.createManual(new CreateManualTarget(req.name(), PageAddress.clean(req.url()), req.price(),
                req.threshold(), req.currency(), req.intervalSeconds(), req.imageUrl())).getBody().id();
        return ResponseEntity.status(HttpStatus.CREATED).body(Product.of(views.one(id).orElseThrow()));
    }

    @PostMapping("/price")
    Saved price(@RequestHeader(name = HEADER, required = false) String key, @Valid @RequestBody SeenPrice req) {
        requireConnected(key);
        List<TargetView> matches = matching(req.url());
        if (matches.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "This page isn't on your watchlist.");
        }
        TargetView t = matches.getFirst();
        if (!t.manual()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Price Watch checks this product's price itself.");
        }
        if (!t.currency().equals(req.currency())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "The page shows " + req.currency() + ", but you're watching this product in " + t.currency() + ".");
        }
        if (t.lastPrice() != null) {
            if (!req.confirmed() && BigChange.between(t.lastPrice(), req.price())) {
                ProblemDetail p = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
                        "That's a big change from the last price. Check it before saving.");
                p.setProperty("confirm", true);
                throw new ErrorResponseException(HttpStatus.CONFLICT, p, null);
            }
            if (t.lastPrice().compareTo(req.price()) == 0
                    && t.lastPriceAt().plus(SAME_PRICE_WITHIN).isAfter(Instant.now())) {
                return new Saved(false, Product.of(t));
            }
        }
        service.enterPrice(t.id(), req.price());
        return new Saved(true, Product.of(views.one(t.id()).orElseThrow()));
    }

    private List<TargetView> matching(String url) {
        return views.all().stream().filter(t -> PageAddress.same(t.url(), url)).toList();
    }

    private void requireConnected(String key) {
        if (!links.isConnected(key)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "This browser isn't connected to Price Watch.");
        }
    }
}
