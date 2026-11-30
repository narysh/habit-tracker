package dev.habittracker.backend

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import java.time.Duration

/** PostgreSQL can take longer than the library's 10-second default on Windows CI/dev hosts. */
internal fun testPostgresBuilder() = EmbeddedPostgres.builder().setPGStartupWait(Duration.ofSeconds(60))
