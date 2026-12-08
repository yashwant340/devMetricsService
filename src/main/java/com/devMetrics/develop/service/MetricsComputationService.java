package com.devMetrics.develop.service;

import com.devMetrics.develop.entity.Commit;
import com.devMetrics.develop.entity.MetricsSnapshot;
import com.devMetrics.develop.entity.PullRequest;
import com.devMetrics.develop.entity.Repository;
import com.devMetrics.develop.repository.CommitRepository;
import com.devMetrics.develop.repository.ContributorRepository;
import com.devMetrics.develop.repository.MetricsSnapshotRepository;
import com.devMetrics.develop.repository.PullRequestRepository;
import com.devMetrics.develop.repository.RepositoryRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Stream;

@Service
@RequiredArgsConstructor
@Slf4j
@Transactional
public class MetricsComputationService {

    private final PullRequestRepository pullRequestRepository;
    private final CommitRepository commitRepository;
    private final ContributorRepository contributorRepository;
    private final MetricsSnapshotRepository metricsSnapshotRepository;
    private final RepositoryRepository repositoryRepository;

    private static final ZoneId ZONE = ZoneId.systemDefault();

    // Past snapshots are rebuilt from at most this many days of history
    private static final int MAX_BACKFILL_DAYS = 365;

    // Called after every sync completes
    public void computeAndSnapshot(Repository repo) {
        log.info("Computing metrics for: {}", repo.getFullName());

        List<PullRequest> allPrs     = pullRequestRepository.findByRepo(repo);
        List<Commit>      allCommits = commitRepository.findByRepo(repo);

        // Today's snapshot is always recomputed, as of right now
        MetricsSnapshot today = snapshotAsOf(repo, LocalDate.now(), Instant.now(), allPrs, allCommits);

        log.info("Metrics snapshot saved for: {} | health: {}",
                repo.getFullName(), today.getHealthScore());

        backfillHistory(repo, allPrs, allCommits);
    }

    // Rebuild one snapshot per past day from the PR and commit timestamps already
    // stored, so trends work straight after a repo's first sync. The first run
    // rewrites every past day (older snapshots could hold wrong numbers); after
    // that only days with no snapshot, such as when the server was down, are filled.
    private void backfillHistory(
            Repository repo, List<PullRequest> prs, List<Commit> commits) {

        Optional<LocalDate> firstActivity = Stream.concat(
                        prs.stream().map(PullRequest::getOpenedAt),
                        commits.stream().map(Commit::getCommittedAt))
                .filter(Objects::nonNull)
                .min(Comparator.naturalOrder())
                .map(i -> LocalDate.ofInstant(i, ZONE));
        if (firstActivity.isEmpty()) return;

        LocalDate today = LocalDate.now();
        LocalDate start = firstActivity.get();
        if (start.isBefore(today.minusDays(MAX_BACKFILL_DAYS))) {
            start = today.minusDays(MAX_BACKFILL_DAYS);
        }

        boolean rewriteAll = !repo.isHistoryBackfilled();
        Set<LocalDate> existing = new HashSet<>();
        if (!rewriteAll) {
            metricsSnapshotRepository.findByRepoSince(repo, start)
                    .forEach(m -> existing.add(m.getSnapshotDate()));
        }

        int written = 0;
        for (LocalDate day = start; day.isBefore(today); day = day.plusDays(1)) {
            if (existing.contains(day)) continue;
            Instant endOfDay = day.plusDays(1).atStartOfDay(ZONE).toInstant();
            snapshotAsOf(repo, day, endOfDay, prs, commits);
            written++;
        }

        if (rewriteAll) {
            repo.setHistoryBackfilled(true);
            repositoryRepository.save(repo);
        }
        if (written > 0) {
            log.info("Backfilled {} daily snapshots for {}", written, repo.getFullName());
        }
    }

    // Compute and save the snapshot for `date`, counting only what had happened by `asOf`
    private MetricsSnapshot snapshotAsOf(
            Repository repo, LocalDate date, Instant asOf,
            List<PullRequest> allPrs, List<Commit> allCommits) {

        MetricsSnapshot snapshot = metricsSnapshotRepository
                .findByRepoAndSnapshotDate(repo, date)
                .orElseGet(() -> MetricsSnapshot.builder()
                        .repo(repo)
                        .snapshotDate(date)
                        .build());

        List<PullRequest> prs = allPrs.stream()
                .filter(p -> p.getOpenedAt() != null && !p.getOpenedAt().isAfter(asOf))
                .toList();
        List<Commit> commits = allCommits.stream()
                .filter(c -> c.getCommittedAt() == null || !c.getCommittedAt().isAfter(asOf))
                .toList();

        computePrMetrics(snapshot, prs, asOf);
        computeChurnMetrics(snapshot, commits);
        computeVelocityMetrics(snapshot, prs, commits, asOf);
        computeHealthScore(snapshot);

        return metricsSnapshotRepository.save(snapshot);
    }

    // A PR's state at `asOf`, from its timestamps rather than its current state
    private static String stateAsOf(PullRequest p, Instant asOf) {
        if (p.getMergedAt() != null && !p.getMergedAt().isAfter(asOf)) return "merged";
        if (p.getClosedAt() != null && !p.getClosedAt().isAfter(asOf)) return "closed";
        return "open";
    }

    // ── PR Metrics ──────────────────────────────────────────────────────

    private void computePrMetrics(
            MetricsSnapshot snapshot, List<PullRequest> prs, Instant asOf) {

        long openCount   = prs.stream()
                .filter(p -> "open".equals(stateAsOf(p, asOf)))
                .count();

        long mergedCount = prs.stream()
                .filter(p -> "merged".equals(stateAsOf(p, asOf)))
                .count();

        long closedCount = prs.stream()
                .filter(p -> "closed".equals(stateAsOf(p, asOf)))
                .count();

        snapshot.setOpenPrCount((int) openCount);
        snapshot.setMergedPrCount((int) mergedCount);
        snapshot.setClosedPrCount((int) closedCount);

        // Avg merge time — only PRs that were actually merged
        OptionalDouble avgMergeHours = prs.stream()
                .filter(p -> "merged".equals(stateAsOf(p, asOf)))
                .filter(p -> p.getOpenedAt() != null
                        && p.getMergedAt() != null)
                .mapToLong(p -> Duration.between(
                        p.getOpenedAt(), p.getMergedAt()).toMinutes())
                .average();

        snapshot.setAvgPrMergeHours(
                avgMergeHours.isPresent()
                        ? round2(avgMergeHours.getAsDouble() / 60.0)
                        : null
        );

        // Avg time to first review
        OptionalDouble avgReviewHours = prs.stream()
                .filter(p -> p.getOpenedAt() != null
                        && p.getFirstReviewAt() != null
                        && !p.getFirstReviewAt().isAfter(asOf))
                .mapToLong(p -> Duration.between(
                        p.getOpenedAt(), p.getFirstReviewAt()).toMinutes())
                .average();

        snapshot.setAvgTimeToFirstReviewHours(
                avgReviewHours.isPresent()
                        ? round2(avgReviewHours.getAsDouble() / 60.0)
                        : null
        );
    }

    // ── Code Churn ──────────────────────────────────────────────────────

    private void computeChurnMetrics(
            MetricsSnapshot snapshot, List<Commit> commits) {

        int totalAdded   = commits.stream()
                .filter(c -> c.getAdditions() != null)
                .mapToInt(Commit::getAdditions)
                .sum();

        int totalDeleted = commits.stream()
                .filter(c -> c.getDeletions() != null)
                .mapToInt(Commit::getDeletions)
                .sum();

        int totalFiles   = commits.stream()
                .filter(c -> c.getChangedFiles() != null)
                .mapToInt(Commit::getChangedFiles)
                .sum();

        snapshot.setTotalLinesAdded(totalAdded);
        snapshot.setTotalLinesDeleted(totalDeleted);
        snapshot.setTotalCommits(commits.size());

        // Churn ratio: what proportion of all touched lines were deletions?
        // High churn ratio = lots of rewrites. Healthy range: 0.2 – 0.45
        int total = totalAdded + totalDeleted;
        snapshot.setChurnRatio(
                total > 0
                        ? round2((double) totalDeleted / total)
                        : 0.0
        );
    }

    // ── Contributor Velocity ─────────────────────────────────────────────

    private void computeVelocityMetrics(
            MetricsSnapshot snapshot,
            List<PullRequest> prs,
            List<Commit> commits,
            Instant asOf) {

        // Active = contributed at least once in the 30 days before asOf
        Instant thirtyDaysAgo = asOf.minus(30, ChronoUnit.DAYS);

        Set<String> activeContributorLogins = new HashSet<>();

        commits.stream()
                .filter(c -> c.getCommittedAt() != null
                        && c.getCommittedAt().isAfter(thirtyDaysAgo))
                .filter(c -> c.getAuthor() != null)
                .forEach(c -> activeContributorLogins
                        .add(c.getAuthor().getGithubLogin()));

        prs.stream()
                .filter(p -> p.getOpenedAt() != null
                        && p.getOpenedAt().isAfter(thirtyDaysAgo))
                .filter(p -> p.getAuthor() != null)
                .forEach(p -> activeContributorLogins
                        .add(p.getAuthor().getGithubLogin()));

        snapshot.setActiveContributors(activeContributorLogins.size());

        if (activeContributorLogins.isEmpty()) {
            snapshot.setAvgPrsPerContributorPerWeek(0.0);
            snapshot.setAvgCommitsPerContributorPerWeek(0.0);
            return;
        }

        // Velocity window — last 4 weeks
        Instant fourWeeksAgo = asOf.minus(28, ChronoUnit.DAYS);
        double weeks = 4.0;

        long recentPrs = prs.stream()
                .filter(p -> p.getOpenedAt() != null
                        && p.getOpenedAt().isAfter(fourWeeksAgo))
                .count();

        long recentCommits = commits.stream()
                .filter(c -> c.getCommittedAt() != null
                        && c.getCommittedAt().isAfter(fourWeeksAgo))
                .count();

        double contributors = activeContributorLogins.size();

        snapshot.setAvgPrsPerContributorPerWeek(
                round2(recentPrs / contributors / weeks));

        snapshot.setAvgCommitsPerContributorPerWeek(
                round2(recentCommits / contributors / weeks));
    }

    // ── Health Score (0–100) ─────────────────────────────────────────────

    // Composite score — weighted across 4 dimensions.
    // Each dimension scores 0–25, total max = 100.
    private void computeHealthScore(MetricsSnapshot snapshot) {
        int score = 0;

        // 1. Review speed (25 pts)
        //    < 4h  = 25, < 12h = 20, < 24h = 15, < 48h = 8, else = 0
        if (snapshot.getAvgTimeToFirstReviewHours() != null) {
            double reviewHours = snapshot.getAvgTimeToFirstReviewHours();
            if      (reviewHours < 4)  score += 25;
            else if (reviewHours < 12) score += 20;
            else if (reviewHours < 24) score += 15;
            else if (reviewHours < 48) score += 8;
        }

        // 2. Merge speed (25 pts)
        //    < 24h = 25, < 48h = 20, < 96h = 12, < 168h = 6, else = 0
        if (snapshot.getAvgPrMergeHours() != null) {
            double mergeHours = snapshot.getAvgPrMergeHours();
            if      (mergeHours < 24)  score += 25;
            else if (mergeHours < 48)  score += 20;
            else if (mergeHours < 96)  score += 12;
            else if (mergeHours < 168) score += 6;
        }

        // 3. Churn health (25 pts)
        //    0.2–0.4 is ideal (balanced rewrites)
        //    < 0.1 = no cleanup, > 0.6 = too much churn
        if (snapshot.getChurnRatio() != null) {
            double churn = snapshot.getChurnRatio();
            if      (churn >= 0.2 && churn <= 0.4) score += 25;
            else if (churn >= 0.1 && churn <= 0.5) score += 18;
            else if (churn >= 0.05)                 score += 10;
        }

        // 4. Team activity (25 pts)
        //    Based on active contributors + commit velocity
        int activeContribs = snapshot.getActiveContributors() != null
                ? snapshot.getActiveContributors() : 0;
        double commitVelocity = snapshot
                .getAvgCommitsPerContributorPerWeek() != null
                ? snapshot.getAvgCommitsPerContributorPerWeek() : 0;

        if      (activeContribs >= 3 && commitVelocity >= 3) score += 25;
        else if (activeContribs >= 2 && commitVelocity >= 2) score += 18;
        else if (activeContribs >= 1 && commitVelocity >= 1) score += 10;
        else if (activeContribs >= 1)                         score += 5;

        snapshot.setHealthScore(Math.min(100, score));
    }

    // ── Helper ───────────────────────────────────────────────────────────

    private double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }
}
