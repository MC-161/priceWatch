package dev.pricewatch.target;

import dev.pricewatch.poll.PollRecord;
import dev.pricewatch.poll.PollRepository;
import dev.pricewatch.poll.UrlGuard;
import dev.pricewatch.price.Money;
import dev.pricewatch.price.PriceParser;
import dev.pricewatch.schedule.JobRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.math.BigDecimal;
import java.net.URI;
import java.util.Currency;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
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
    private final TargetRepository targets;
    private final PollRepository polls;
    private final JobRepository jobs;
    private final UrlGuard guard;

    public TargetController(TargetService targetService, TargetRepository targets, PollRepository polls,
            JobRepository jobs, UrlGuard guard) {
        this.targetService = targetService;
        this.targets = targets;
        this.polls = polls;
        this.jobs = jobs;
        this.guard = guard;
    }

    public record CreateTarget(
            @NotBlank @Pattern(regexp = "https?://.+") String url,
            @NotBlank String selector,
            @NotNull @DecimalMin(value = "0", inclusive = false) @Digits(integer = 15, fraction = 4) BigDecimal threshold,
            @NotBlank @Pattern(regexp = "[A-Z]{3}") String currency,
            @Min(60) int intervalSeconds) {
    }

    @PostMapping
    public ResponseEntity<Target> create(@Valid @RequestBody CreateTarget req) {
        requireValidSelector(req.selector());
        requireAllowedUrl(req.url());
        Money threshold = new Money(req.threshold(), currency(req.currency()));
        Target t = targetService.create(req.url(), req.selector(), threshold, req.intervalSeconds());
        return ResponseEntity.created(URI.create("/targets/" + t.id())).body(t);
    }

    @GetMapping
    public List<Target> list() {
        return targets.findAll();
    }

    @GetMapping("/{id}")
    public Target get(@PathVariable long id) {
        return targets.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    /**
     * Ask for a poll as soon as possible. It makes the job due and lets the scheduler claim it,
     * rather than polling here: polling here would skip the claim and could run alongside a
     * scheduled poll of the same target. So the answer is 202, and the price appears in history.
     */
    @PostMapping("/{id}/poll")
    public ResponseEntity<Void> pollSoon(@PathVariable long id) {
        get(id);
        jobs.dueNow(id);
        return ResponseEntity.accepted().location(URI.create("/targets/" + id + "/history")).build();
    }

    @GetMapping("/{id}/history")
    public List<PollRecord> history(@PathVariable long id, @RequestParam(defaultValue = "100") int limit) {
        get(id);
        if (limit < 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "limit must be at least 1");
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

    private static void requireValidSelector(String selector) {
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
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "unknown currency: " + code);
        }
    }
}
