package com.devMetrics.develop.service;

import com.devMetrics.develop.dto.GitHubCommitDto;
import com.devMetrics.develop.dto.GitHubPrDto;
import com.devMetrics.develop.dto.GitHubReviewDto;
import com.devMetrics.develop.exceptions.GitHubApiException;
import com.devMetrics.develop.exceptions.RepoNotFoundException;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Service;
import io.netty.channel.ChannelOption;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;
import reactor.util.retry.Retry;
import reactor.util.retry.RetryBackoffSpec;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

@Service
@Slf4j
public class GitHubApiService {

    private final WebClient webClient;

    // A stalled connection used to hang a sync until the OS reset it (12+ minutes).
    // Fail a read that goes quiet for 30 s, and retry connection-level failures and
    // GitHub 5xx responses a few times with backoff.
    private static final RetryBackoffSpec RETRY = Retry.backoff(3, Duration.ofSeconds(1))
            .filter(GitHubApiService::isTransient)
            .onRetryExhaustedThrow((spec, signal) -> signal.failure());

    private static boolean isTransient(Throwable e) {
        return e instanceof WebClientRequestException
                || (e instanceof WebClientResponseException r && r.getStatusCode().is5xxServerError());
    }

    public GitHubApiService() {
        // Drop idle pooled connections before GitHub closes them, so a reused one isn't dead
        ConnectionProvider pool = ConnectionProvider.builder("github")
                .maxIdleTime(Duration.ofSeconds(20))
                .build();
        HttpClient http = HttpClient.create(pool)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 10_000)
                .responseTimeout(Duration.ofSeconds(30));

        this.webClient = WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(http))
                .baseUrl("https://api.github.com")
                .defaultHeader("Accept", "application/vnd.github+json")
                .defaultHeader("X-GitHub-Api-Version", "2022-11-28")
                // A single-commit response includes the full diff, which can pass the
                // 256 KB default for a large commit (lockfiles, generated code).
                .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(16 * 1024 * 1024))
                .build();
    }

    // Fetch repos the authenticated user can access
    public List<GitHubRepoDto> fetchUserRepos(String accessToken) {
        return webClient.get()
                .uri(uriBuilder -> uriBuilder
                        .path("/user/repos")
                        .queryParam("sort", "updated")
                        .queryParam("per_page", "100")
                        .queryParam("affiliation", "owner,collaborator,organization_member")
                        .build())
                .header("Authorization", "Bearer " + accessToken)
                .retrieve()
                .bodyToFlux(GitHubRepoDto.class)
                .collectList()
                .block();
    }

    // Fetch a single repo by full name — used to validate on connect
    public GitHubRepoDto fetchRepo(String accessToken, String fullName) {
        return webClient.get()
                .uri("/repos/" + fullName)
                .header("Authorization", "Bearer " + accessToken)
                .retrieve()
                .onStatus(HttpStatusCode::is4xxClientError, res -> {
                    if (res.statusCode() == HttpStatus.NOT_FOUND) {
                        return Mono.error(new RepoNotFoundException(
                                "Repo not found: " + fullName));
                    }
                    return Mono.error(new GitHubApiException(
                            "GitHub API error: " + res.statusCode()));
                })
                .bodyToMono(GitHubRepoDto.class)
                .block();
    }

    // DTO that maps GitHub's /repos response
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record GitHubRepoDto(
            @JsonProperty("id")          Long id,
            @JsonProperty("name")        String name,
            @JsonProperty("full_name")   String fullName,
            @JsonProperty("private")     boolean isPrivate,
            @JsonProperty("description") String description,
            @JsonProperty("language")    String language,
            @JsonProperty("stargazers_count") Integer starsCount,
            @JsonProperty("default_branch")   String defaultBranch,
            @JsonProperty("owner")       OwnerDto owner,
            @JsonProperty("updated_at")  String updatedAt
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record OwnerDto(
            @JsonProperty("login") String login
    ) {}

    // Fetch all PRs for a repo — paginates through all pages
    public List<GitHubPrDto> fetchPullRequests(
            String accessToken, String fullName) {

        log.info("Fetching pull requests for full name {}", fullName);
        List<GitHubPrDto> all = new ArrayList<>();
        int page = 1;

        while (true) {
            log.info("Fetching pull requests inside while loop {}", fullName);
            final int p = page;
            List<GitHubPrDto> batch = webClient.get()
                    .uri(uriBuilder -> uriBuilder
                            .path("/repos/" + fullName + "/pulls")
                            .queryParam("state", "all")
                            .queryParam("per_page", "100")
                            .queryParam("page", p)
                            .build())
                    .header("Authorization", "Bearer " + accessToken)
                    .retrieve()
                    .bodyToFlux(GitHubPrDto.class)
                    .collectList()
                    .retryWhen(RETRY)
                    .block();

            log.info("Fetched pull request{}", fullName);
            if (batch == null || batch.isEmpty()) break;
            all.addAll(batch);
            if (batch.size() < 100) break;
            page++;
        }

        log.info("Fetched {} PRs for {}", all.size(), fullName);
        return all;
    }

    // Fetch reviews for a single PR
    public List<GitHubReviewDto> fetchReviews(
            String accessToken, String fullName, Integer prNumber) {

        return webClient.get()
                .uri("/repos/" + fullName + "/pulls/" + prNumber + "/reviews")
                .header("Authorization", "Bearer " + accessToken)
                .retrieve()
                .bodyToFlux(GitHubReviewDto.class)
                .collectList()
                .retryWhen(RETRY)
                .block();
    }

    // Fetch commits for a repo. A null `since` fetches the complete history;
    // otherwise GitHub returns only commits after that timestamp.
    public List<GitHubCommitDto> fetchCommits(
            String accessToken, String fullName, Instant since) {

        List<GitHubCommitDto> all = new ArrayList<>();
        int page = 1;

        while (true) {
            final int p = page;
            List<GitHubCommitDto> batch = webClient.get()
                    .uri(uriBuilder -> uriBuilder
                            .path("/repos/" + fullName + "/commits")
                            .queryParam("per_page", "100")
                            .queryParam("page", p)
                            .queryParamIfPresent(
                                    "since",
                                    Optional.ofNullable(since).map(Instant::toString))
                            .build())
                    .header("Authorization", "Bearer " + accessToken)
                    .retrieve()
                    .bodyToFlux(GitHubCommitDto.class)
                    .collectList()
                    .retryWhen(RETRY)
                    .block();

            if (batch == null || batch.isEmpty()) break;
            all.addAll(batch);
            if (batch.size() < 100) break;
            page++;
        }

        log.info("Fetched {} commits for {}", all.size(), fullName);
        return all;
    }

    // Fetch a single commit for stats (additions/deletions)
    // The list endpoint doesn't include stats — need individual fetch
    public GitHubCommitDto fetchCommit(
            String accessToken, String fullName, String sha) {

        return webClient.get()
                .uri("/repos/" + fullName + "/commits/" + sha)
                .header("Authorization", "Bearer " + accessToken)
                .retrieve()
                .bodyToMono(GitHubCommitDto.class)
                .retryWhen(RETRY)
                .block();
    }
}
