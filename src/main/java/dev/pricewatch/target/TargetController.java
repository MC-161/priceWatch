package dev.pricewatch.target;

import dev.pricewatch.poll.PollRecord;
import dev.pricewatch.poll.PollRepository;
import dev.pricewatch.poll.UrlGuard;
import dev.pricewatch.price.Money;
import dev.pricewatch.price.PriceParser;
import dev.pricewatch.schedule.JobRepository;
import dev.pricewatch.schedule.Pause;
import dev.pricewatch.target.TargetViews.TargetView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.net.URI;
import java.util.Currency;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/targets")
public class TargetController {

    private final TargetService targetService;
    private final TargetViews views;
    private final PollRepository polls;
    private final JobRepository jobs;
    private final UrlGuard guard;
    private final Pause pause;

    public TargetController(TargetService targetService, TargetViews views, PollRepository polls,
            JobRepository jobs, UrlGuard guard, Pause pause) {
        this.targetService = targetService;
        this.views = views;
        this.polls = polls;
        this.jobs = jobs;
        this.guard = guard;
        this.pause = pause;
    }

    public record CreateTarget(
            @Size(max = 120, message = "Keep the name under 120 characters") String name,
            @NotBlank(message = "Enter the page's address")
            @Pattern(regexp = "https?://.+", message = "The address must start with http:// or https://") String url,
            @NotBlank(message = "Choose which price on the page to watch") String selector,
            @NotNull(message = "Enter the price to alert at")
            @DecimalMin(value = "0", inclusive = false, message = "The alert price must be more than zero")
            @Digits(integer = 15, fraction = 4, message = "Use at most 4 decimal places") BigDecimal threshold,
            @NotBlank @Pattern(regexp = "[A-Z]{3}", message = "Use a three-letter currency code, such as GBP") String currency,
            @Min(value = 60, message = "Check at most once a minute") int intervalSeconds,
            @Size(max = 2048) @Pattern(regexp = "https?://.+", message = "The picture's address must start with http:// or https://") String imageUrl) {
    }

    /** For a shop that refuses automated requests: the person enters the price, now and later. */
    public record CreateManualTarget(
            @Size(max = 120, message = "Keep the name under 120 characters") String name,
            @NotBlank(message = "Enter the page's address")
            @Pattern(regexp = "https?://.+", message = "The address must start with http:// or https://") String url,
            @NotNull(message = "Enter the price on the page now")
            @DecimalMin(value = "0", inclusive = false, message = "The price must be more than zero")
            @Digits(integer = 15, fraction = 4, message = "Use at most 4 decimal places") BigDecimal price,
            @NotNull(message = "Enter the price to alert at")
            @DecimalMin(value = "0", inclusive = false, message = "The alert price must be more than zero")
            @Digits(integer = 15, fraction = 4, message = "Use at most 4 decimal places") BigDecimal threshold,
            @NotBlank @Pattern(regexp = "[A-Z]{3}", message = "Use a three-letter currency code, such as GBP") String currency,
            @Min(value = 3600, message = "Remind at most once an hour") int intervalSeconds,
            @Size(max = 2048) @Pattern(regexp = "https?://.+", message = "The picture's address must start with http:// or https://") String imageUrl) {
    }

    public record EnterPrice(
            @NotNull(message = "Enter the price on the page now")
            @DecimalMin(value = "0", inclusive = false, message = "The price must be more than zero")
            @Digits(integer = 15, fraction = 4, message = "Use at most 4 decimal places") BigDecimal price) {
    }

    /** Every field optional: only those present change. */
    public record UpdateTarget(
            @Size(max = 120, message = "Keep the name under 120 characters") String name,
            @DecimalMin(value = "0", inclusive = false, message = "The alert price must be more than zero")
            @Digits(integer = 15, fraction = 4, message = "Use at most 4 decimal places") BigDecimal threshold,
            @Min(value = 60, message = "Check at most once a minute") Integer intervalSeconds) {
    }

    @PostMapping
    public ResponseEntity<Target> create(@Valid @RequestBody CreateTarget req) {
        requireValidSelector(req.selector());
        requireAllowedUrl(req.url());
        Money threshold = new Money(req.threshold(), currency(req.currency()));
        Target t = targetService.create(blankToNull(req.name()), req.url(), req.selector(), threshold, req.intervalSeconds(),
                guard.safePicture(req.imageUrl()));
        return ResponseEntity.created(URI.create("/targets/" + t.id())).body(t);
    }

    @PostMapping("/manual")
    public ResponseEntity<Target> createManual(@Valid @RequestBody CreateManualTarget req) {
        requireAllowedUrl(req.url());
        Currency currency = currency(req.currency());
        Target t = targetService.createManual(blankToNull(req.name()), req.url(), new Money(req.threshold(), currency),
                req.intervalSeconds(), new Money(req.price(), currency), guard.safePicture(req.imageUrl()));
        return ResponseEntity.created(URI.create("/targets/" + t.id())).body(t);
    }

    /** Save a price the person read off the page themselves. Only for manual targets. */
    @PostMapping("/{id}/price")
    public PollRecord enterPrice(@PathVariable long id, @Valid @RequestBody EnterPrice req) {
        try {
            return targetService.enterPrice(id, req.price())
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No target " + id));
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Price Watch checks this product's price itself.");
        }
    }

    @GetMapping
    public List<TargetView> list() {
        return views.all();
    }

    @GetMapping("/{id}")
    public TargetView get(@PathVariable long id) {
        return views.one(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No target " + id));
    }

    @PatchMapping("/{id}")
    public TargetView update(@PathVariable long id, @Valid @RequestBody UpdateTarget req) {
        get(id);
        targetService.update(id, req.name(), req.threshold(), req.intervalSeconds());
        return get(id);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable long id) {
        if (!targetService.delete(id)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No target " + id);
        }
        return ResponseEntity.noContent().build();
    }

    /**
     * Ask for a poll as soon as possible. It makes the job due and lets the scheduler claim it,
     * rather than polling here: polling here would skip the claim and could run alongside a
     * scheduled poll of the same target. So the answer is 202, and the price appears in history.
     */
    @PostMapping("/{id}/poll")
    public ResponseEntity<Void> pollSoon(@PathVariable long id) {
        if (get(id).manual()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "This shop blocks automatic checks. Look the price up and enter it instead.");
        }
        if (pause.isPaused()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Checks are paused. Resume them first.");
        }
        jobs.dueNow(id);
        return ResponseEntity.accepted().location(URI.create("/targets/" + id + "/history")).build();
    }

    /**
     * Newest first, {@code limit} at most. With {@code days}, instead every poll in that window,
     * oldest first, for the chart.
     */
    @GetMapping("/{id}/history")
    public List<PollRecord> history(@PathVariable long id, @RequestParam(defaultValue = "100") int limit,
            @RequestParam(required = false) Integer days) {
        get(id);
        if (limit < 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "limit must be at least 1");
        }
        if (days != null) {
            if (days < 1 || days > 365) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "days must be between 1 and 365");
            }
            return polls.recent(id, days, 5000);
        }
        return polls.history(id, Math.min(limit, 1000));
    }

    private void requireAllowedUrl(String url) {
        try {
            Target.hostOf(url);
            guard.check(url);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "That isn't a valid web address.");
        } catch (UrlGuard.BlockedUrlException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    static void requireValidSelector(String selector) {
        try {
            PriceParser.validate(selector);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "That isn't a valid selector: " + selector);
        }
    }

    private static Currency currency(String code) {
        try {
            return Currency.getInstance(code);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown currency: " + code);
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }
}
