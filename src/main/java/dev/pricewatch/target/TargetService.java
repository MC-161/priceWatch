package dev.pricewatch.target;

import dev.pricewatch.price.Money;
import dev.pricewatch.schedule.JobRepository;
import dev.pricewatch.source.SourceHealth;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TargetService {

    private final TargetRepository targets;
    private final JobRepository jobs;
    private final SourceHealth sources;

    public TargetService(TargetRepository targets, JobRepository jobs, SourceHealth sources) {
        this.targets = targets;
        this.jobs = jobs;
        this.sources = sources;
    }

    /** Target and job commit together. Half of this would be a target that never polls. */
    @Transactional
    public Target create(String url, String selector, Money threshold, int intervalSeconds) {
        Target t = targets.insert(url, selector, threshold, intervalSeconds);
        jobs.insert(t.id());
        sources.register(t.host());
        return t;
    }
}
