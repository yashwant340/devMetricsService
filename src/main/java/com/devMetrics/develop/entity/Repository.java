package com.devMetrics.develop.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "repositories")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class Repository {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.EAGER)
    @JoinColumn(name = "owner_id", nullable = false)
    private User owner;

    @Column(name = "github_repo_id", unique = true, nullable = false)
    private Long githubRepoId;

    @Column(name = "full_name", nullable = false)
    private String fullName;

    @Column(name = "name", nullable = false)
    private String name;

    @Column(name = "owner_login", nullable = false)
    private String ownerLogin;

    @Column(name = "description")
    private String description;

    @Column(name = "default_branch")
    private String defaultBranch;

    @Column(name = "is_private")
    private boolean isPrivate;

    @Column(name = "stars_count")
    private Integer starsCount;

    @Column(name = "language")
    private String language;

    /**
     * A disconnected repository remains in the database so its contributors,
     * pull requests, commits, and metric snapshots retain their foreign keys.
     */
    @Builder.Default
    @Column(name = "connected", nullable = false, columnDefinition = "boolean default true")
    private boolean connected = true;

    @Column(name = "last_synced_at")
    private Instant lastSyncedAt;

    /** When the latest sync failed, and why. Both are cleared by a successful sync. */
    @Column(name = "last_sync_failed_at")
    private Instant lastSyncFailedAt;

    @Column(name = "last_sync_error", length = 500)
    private String lastSyncError;

    /**
     * Set only after the complete commit history has been imported. This lets
     * repositories created before full-history sync was introduced backfill on
     * their next sync, then use efficient incremental updates afterwards.
     */
    @Builder.Default
    @Column(name = "commit_history_synced", nullable = false, columnDefinition = "boolean default false")
    private boolean commitHistorySynced = false;

    /**
     * Set once past daily snapshots have been rebuilt from the stored PRs and
     * commits. Later syncs only fill in days that have no snapshot.
     */
    @Builder.Default
    @Column(name = "history_backfilled", nullable = false, columnDefinition = "boolean default false")
    private boolean historyBackfilled = false;

    @Column(name = "created_at", updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at")
    private Instant updatedAt;

    @PrePersist
    void onCreate() { createdAt = Instant.now(); updatedAt = Instant.now(); }

    @PreUpdate
    void onUpdate() { updatedAt = Instant.now(); }
}
