package com.beautica.master.timeblock.entity;

import com.beautica.common.AuditableEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

/**
 * Phase 611 (SCH-70) — a private calendar note on one master: {@code [startsAt, endsAt)} as instants plus a 1-200
 * character description. While it exists no slot overlapping it is offered or accepted on any path. Never exposed to
 * clients; deleted with the master (FK cascade). No public setters: created through {@link #create}, changed through
 * {@link #reschedule}.
 */
@Entity
@Table(name = "master_time_blocks")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class MasterTimeBlock extends AuditableEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "master_id", nullable = false, updatable = false)
    private UUID masterId;

    @Column(name = "starts_at", nullable = false)
    private Instant startsAt;

    @Column(name = "ends_at", nullable = false)
    private Instant endsAt;

    @Column(nullable = false, length = 200)
    private String description;

    @Column(name = "created_by", updatable = false)
    private UUID createdBy;

    private MasterTimeBlock(UUID masterId, Instant startsAt, Instant endsAt, String description, UUID createdBy) {
        this.masterId = masterId;
        this.startsAt = startsAt;
        this.endsAt = endsAt;
        this.description = description;
        this.createdBy = createdBy;
    }

    public static MasterTimeBlock create(
            UUID masterId, Instant startsAt, Instant endsAt, String description, UUID createdBy) {
        return new MasterTimeBlock(masterId, startsAt, endsAt, description, createdBy);
    }

    public void reschedule(Instant startsAt, Instant endsAt, String description) {
        this.startsAt = startsAt;
        this.endsAt = endsAt;
        this.description = description;
    }
}
