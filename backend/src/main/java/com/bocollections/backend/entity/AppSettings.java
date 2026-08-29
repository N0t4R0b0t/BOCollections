package com.bocollections.backend.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** A single-row runtime settings table (fixed id=1 — see V15 migration) rather than scattered
 * env vars, so it's toggleable from the Settings page without a redeploy. */
@Entity
@Table(name = "app_settings")
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AppSettings {

    @Id
    private Long id;

    @Column(name = "registration_enabled", nullable = false)
    private Boolean registrationEnabled;
}
