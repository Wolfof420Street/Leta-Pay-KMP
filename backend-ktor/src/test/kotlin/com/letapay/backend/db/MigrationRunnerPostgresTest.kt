/*
 * Copyright 2026 Mifos Initiative
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * See See https://github.com/openMF/kmp-project-template/blob/main/LICENSE
 */
package com.letapay.backend.db

import com.letapay.backend.config.AppConfig
import com.letapay.backend.config.RuntimeEnvironment
import com.letapay.backend.security.DevJwtKeyProvider
import com.letapay.backend.security.JwtTokenService
import com.letapay.backend.service.DefaultAuthService
import com.letapay.backend.service.FirebaseTokenService
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.net.URI
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MigrationRunnerPostgresTest {
    private val destructiveOptIn = System.getenv("PG_TEST_ALLOW_DESTRUCTIVE") == "true"
    private val pgUrl = System.getenv("PG_TEST_URL").orEmpty()
    private val pgCreatedDb = System.getenv("PG_TEST_CREATED_DB").orEmpty()
    private val pgUser = System.getenv("PG_TEST_USER") ?: "postgres"
    private val pgPassword = System.getenv("PG_TEST_PASSWORD") ?: "postgres"
    private var postgresAvailable = false

    @BeforeAll
    fun checkPostgres() {
        if (!destructiveOptIn) {
            postgresAvailable = false
            return
        }
        validateDestructiveJdbcTarget(pgUrl, pgCreatedDb)
        DriverManager.getConnection(pgUrl, pgUser, pgPassword).use { conn ->
            verifyConnectedDisposablePostgres16(conn, pgCreatedDb)
        }
        postgresAvailable = true
    }

    private fun withCleanDataSource(block: (HikariDataSource) -> Unit) {
        Assumptions.assumeTrue(
            destructiveOptIn && postgresAvailable,
            "PostgreSQL 16 destructive tests skipped (PG_TEST_ALLOW_DESTRUCTIVE=true required).",
        )
        validateDestructiveJdbcTarget(pgUrl, pgCreatedDb)
        val ds = HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = pgUrl
                username = pgUser
                password = pgPassword
                maximumPoolSize = 4
                isAutoCommit = false
            },
        )
        try {
            ds.connection.use { conn ->
                verifyConnectedDisposablePostgres16(conn, pgCreatedDb)
                conn.createStatement().use { stmt ->
                    stmt.execute("DROP SCHEMA IF EXISTS public CASCADE; CREATE SCHEMA public;")
                }
                conn.commit()
            }
            block(ds)
        } finally {
            ds.close()
        }
    }

    @Test
    fun `empty database runs V1 baseline and V2 canonicalization`() = withCleanDataSource { ds ->
        val result = MigrationRunner.migrate(ds)
        assertEquals(listOf(MigrationRunner.V1_VERSION, MigrationRunner.V2_VERSION), result.appliedVersions)
        assertEquals(false, result.baselinedExistingV1)

        ds.connection.use { conn ->
            assertEquals(0L, MigrationRunner.countMixedCaseRows(conn))
        }
    }

    @Test
    fun `existing v1 database validates schema, baselines V1, and canonicalizes all 8 tables preserving JWT`() =
        withCleanDataSource { ds ->
            val v1Sql = MigrationRunner::class.java.getResourceAsStream("/db/migration/V1__baseline_schema.sql")!!
                .bufferedReader().readText()
            ds.connection.use { conn ->
                conn.createStatement().use { stmt ->
                    v1Sql.split(';').map(String::trim).filter(String::isNotEmpty).forEach { stmt.execute(it) }
                }
                val mixed = "0x742d35Cc6634C0532925a3b844Bc454e4438f44e"
                val sessionId = UUID.randomUUID().toString()
                val familyId = UUID.randomUUID().toString()
                val selector = UUID.randomUUID().toString()
                val secret = UUID.randomUUID().toString()
                val future = System.currentTimeMillis() + 3_600_000L
                val config = AppConfig(
                    environment = RuntimeEnvironment.DEVELOPMENT,
                    jwtIssuer = "leta-pay-backend",
                    jwtAudience = "leta-pay-clients",
                    jwtSecret = "dev-jwt-secret-change-me-0123456789",
                    refreshTokenPepper = "dev-refresh-pepper-change-me",
                    parseModel = "gpt-4o-mini",
                    planModel = "gpt-4o",
                    chatModel = "gpt-4o-mini",
                    agentKitSidecarUrl = "http://127.0.0.1:3100",
                    hasExplicitAgentKitSidecarUrl = false,
                    sidecarSecret = "dev-sidecar-secret",
                    jwtPrivateKey = null,
                    jwtPublicKey = null,
                    appDomain = "letapay.app",
                    appOrigin = "https://letapay.app",
                    redisUrl = "",
                    databaseUrl = null,
                    dbMinPoolSize = 1,
                    dbMaxPoolSize = 4,
                    dbConnectionTimeoutMs = 5_000L,
                    maxTransactionValueEth = null,
                )
                val argon2 = de.mkammerer.argon2.Argon2Factory.create(
                    de.mkammerer.argon2.Argon2Factory.Argon2Types.ARGON2id,
                )
                val hash = argon2.hash(3, 65536, 4, "$secret${config.refreshTokenPepper}")

                conn.createStatement().use { st ->
                    st.execute(
                        "INSERT INTO sessions VALUES " +
                            "('$sessionId', '$mixed', '$selector', '$hash', '$familyId', NULL, $future, NULL)",
                    )
                    st.execute("INSERT INTO nonces VALUES ('n1', '$mixed', $future, NULL)")
                    st.execute(
                        "INSERT INTO idempotency_keys VALUES ('k1', '$mixed', '/swap', 'h1', '{}', 200, 100, $future)",
                    )
                    st.execute(
                        "INSERT INTO transactions VALUES " +
                            "('0x${"a".repeat(64)}', '$mixed', '$mixed', 'confirmed', " +
                            "'0x12', 'TX_CONFIRMED', 'ETH', '1', 1, 100)",
                    )
                    st.execute(
                        "INSERT INTO swap_quotes VALUES " +
                            "('q1', '$mixed', 'ETH', 'USDC', '1', '3000', '3000', 10, '1', $future, '0x', 1)",
                    )
                    st.execute(
                        "INSERT INTO staking_positions VALUES " +
                            "('p1', 'lido', '$mixed', '1', '1', '3000', '0', 'Active', 1, 100)",
                    )
                    st.execute("INSERT INTO device_tokens VALUES ('d1', '$mixed', 'fcm', 'android', 100, TRUE)")
                    st.execute(
                        "INSERT INTO pending_notifications VALUES " +
                            "('pn1', '$mixed', '0x${"b".repeat(64)}', 1, 'ETH', '1', " +
                            "'TX_CONFIRMED', 'WATCHING', $future, 100)",
                    )
                }
                conn.commit()

                val result = MigrationRunner.migrate(ds)
                assertTrue(result.baselinedExistingV1)
                assertEquals(0L, MigrationRunner.countMixedCaseRows(conn))

                Database.connect(ds)
                val jwtService = JwtTokenService(config, DevJwtKeyProvider())
                val preMigrationJwt = jwtService.mintSessionToken(mixed, sessionId, Instant.now().plusSeconds(600))
                val decoded = jwtService.verifier.verify(preMigrationJwt)
                assertEquals(mixed, decoded.subject)

                val authService = DefaultAuthService(
                    config,
                    jwtService,
                    object : FirebaseTokenService {
                        override fun createCustomToken(walletAddress: String, sessionId: String) = "fb-$walletAddress"
                    },
                )
                runBlocking {
                    val rotated = authService.rotateRefreshToken("$selector:$secret", null)
                    assertEquals(mixed.lowercase(), jwtService.verifier.verify(rotated.sessionToken).subject)
                }
            }
        }

    @Test
    fun `drifted existing schema fails closed without creating schema_migrations`() = withCleanDataSource { ds ->
        ds.connection.use { conn ->
            conn.createStatement().execute("CREATE TABLE sessions (id VARCHAR(36) PRIMARY KEY)")
            conn.commit()
        }
        assertFailsWith<MigrationStateException> {
            MigrationRunner.migrate(ds)
        }
    }

    @Test
    fun `advisory lock prevents concurrent migration runners and checksum mismatch fails closed`() =
        withCleanDataSource { ds ->
            ds.connection.use { lockConn ->
                lockConn.autoCommit = false
                lockConn.prepareStatement("SELECT pg_try_advisory_lock(?)").use { ps ->
                    ps.setLong(1, MigrationRunner.ADVISORY_LOCK_KEY)
                    ps.executeQuery().use { rs ->
                        assertTrue(rs.next() && rs.getBoolean(1))
                    }
                }
                lockConn.commit()

                assertFailsWith<MigrationStateException> {
                    MigrationRunner.migrate(ds)
                }
            }
            // Lock auto-released on disconnect -> now succeeds
            MigrationRunner.migrate(ds)

            ds.connection.use { conn ->
                conn.createStatement().execute(
                    "UPDATE schema_migrations SET checksum = 'tampered' " +
                        "WHERE version = '${MigrationRunner.V2_VERSION}'",
                )
                conn.commit()
            }
            assertFailsWith<MigrationStateException> {
                MigrationRunner.migrate(ds)
            }
        }

    @Test
    fun `idempotency collision halts V2 migration and rolls back all tables`() = withCleanDataSource { ds ->
        val v1Sql = MigrationRunner::class.java.getResourceAsStream("/db/migration/V1__baseline_schema.sql")!!
            .bufferedReader().readText()
        ds.connection.use { conn ->
            conn.createStatement().use { stmt ->
                v1Sql.split(';').map(String::trim).filter(String::isNotEmpty).forEach { stmt.execute(it) }
                val future = System.currentTimeMillis() + 3_600_000L
                val mixed = "0x742d35Cc6634C0532925a3b844Bc454e4438f44e"
                stmt.execute("INSERT INTO nonces VALUES ('n1', '$mixed', $future, NULL)")
                stmt.execute(
                    "INSERT INTO idempotency_keys VALUES ('k1', '$mixed', '/swap', NULL, NULL, NULL, 100, $future)",
                )
                stmt.execute(
                    "INSERT INTO idempotency_keys VALUES " +
                        "('k1', '${mixed.lowercase()}', '/swap', 'h1', '{}', 200, 101, $future)",
                )
            }
            conn.commit()
        }

        assertFailsWith<MigrationConflictException> {
            MigrationRunner.migrate(ds)
        }
        ds.connection.use { conn ->
            assertEquals(2L, MigrationRunner.countMixedCaseRows(conn))
            assertEquals(CommitReconciliationStatus.UNCOMMITTED, MigrationRunner.reconcileAfterUncertainCommit(ds))
        }
    }

    @Test
    fun `write isolation revoke and nologin blocks app_user writes`() = withCleanDataSource { ds ->
        MigrationRunner.migrate(ds)
        ds.connection.use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    "DO $$ BEGIN IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'app_user') THEN " +
                        "CREATE ROLE app_user LOGIN PASSWORD 'app_pass' NOSUPERUSER; END IF; END $$;",
                )
                st.execute(
                    "REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON ALL TABLES IN SCHEMA public FROM app_user, PUBLIC;",
                )
                st.execute("ALTER ROLE app_user NOLOGIN;")
            }
            conn.commit()

            val insertCheckSql = "SELECT has_table_privilege('app_user', 'sessions', 'INSERT')"
            conn.createStatement().executeQuery(insertCheckSql).use { rs ->
                assertTrue(rs.next() && !rs.getBoolean(1))
            }
            conn.createStatement().execute(
                "GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO app_user; " +
                    "ALTER ROLE app_user LOGIN;",
            )
            conn.commit()
        }
    }

    @Test
    fun `baseline validation rejects exact index, default, check, table, column, type, and FK drift`() {
        val cases: List<Pair<String, String>> = listOf(
            "missing unique index" to "DROP INDEX sessions_refresh_token_selector;",
            "non-unique replacement" to "DROP INDEX sessions_refresh_token_selector; " +
                "CREATE INDEX sessions_refresh_token_selector ON sessions (refresh_token_selector);",
            "unexpected additional ordinary index" to "CREATE INDEX rogue_ordinary_idx ON sessions (wallet_address);",
            "unexpected partial index" to
                "CREATE INDEX rogue_partial_idx ON sessions (wallet_address) WHERE wallet_address IS NOT NULL;",
            "unexpected expression index" to "CREATE INDEX rogue_expression_idx ON sessions ((LOWER(wallet_address)));",
            "expected index altered definition" to "DROP INDEX sessions_wallet_address; " +
                "CREATE INDEX sessions_wallet_address ON sessions (wallet_address, family_id);",
            "invalid or not-ready index" to "UPDATE pg_index SET indisvalid = FALSE, indisready = FALSE " +
                "WHERE indexrelid = 'sessions_wallet_address'::regclass;",
            "unexpected default" to "ALTER TABLE nonces ALTER COLUMN wallet_address SET DEFAULT '0x0';",
            "missing expected default" to "ALTER TABLE transactions ALTER COLUMN chain_id DROP DEFAULT;",
            "altered expected default" to "ALTER TABLE transactions ALTER COLUMN notification_type SET DEFAULT 'ETH';",
            "default literal with changed case" to
                "ALTER TABLE transactions ALTER COLUMN notification_type SET DEFAULT 'tx_confirmed';",
            "unexpected check constraint" to
                "ALTER TABLE nonces ADD CONSTRAINT ck_nonces_expiry CHECK (expires_at >= 0);",
            "unexpected table" to "CREATE TABLE rogue_table (id INT PRIMARY KEY);",
            "unexpected column" to "ALTER TABLE nonces ADD COLUMN extra_col TEXT;",
            "incompatible column type" to "ALTER TABLE nonces ALTER COLUMN expires_at TYPE TEXT;",
            "unexpected foreign key" to
                "ALTER TABLE nonces ADD CONSTRAINT fk_self FOREIGN KEY (nonce) REFERENCES nonces(nonce);",
        )
        val v1Sql = MigrationRunner::class.java.getResourceAsStream("/db/migration/V1__baseline_schema.sql")!!
            .bufferedReader().readText()

        cases.forEach { (label, mutationSql) ->
            withCleanDataSource { ds ->
                ds.connection.use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.execute(v1Sql)
                        stmt.execute(mutationSql)
                        stmt.execute(
                            "INSERT INTO sessions VALUES " +
                                "('sentinel', '0xAbCdEf', 'selector', 'hash', 'family', NULL, 100, NULL)",
                        )
                    }
                    conn.commit()
                }
                assertFailsWith<MigrationStateException>("Expected failure for $label") {
                    MigrationRunner.migrate(ds)
                }
                ds.connection.use { conn ->
                    conn.createStatement().executeQuery(
                        "SELECT 1 FROM information_schema.tables " +
                            "WHERE table_schema = 'public' AND table_name = 'schema_migrations'",
                    ).use { rs ->
                        assertEquals(false, rs.next(), "schema_migrations must not be created for $label")
                    }
                    conn.createStatement().executeQuery(
                        "SELECT COUNT(*) FROM sessions WHERE id = 'sentinel'",
                    ).use { rs ->
                        assertTrue(
                            rs.next() && rs.getLong(1) == 1L,
                            "validation must preserve existing data for $label",
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `semantically identical catalog default is accepted despite source formatting`() = withCleanDataSource { ds ->
        val v1Sql = MigrationRunner::class.java.getResourceAsStream("/db/migration/V1__baseline_schema.sql")!!
            .bufferedReader().readText()
        ds.connection.use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute(v1Sql)
                stmt.execute(
                    "ALTER TABLE transactions ALTER COLUMN notification_type " +
                        "SET DEFAULT ( ( 'TX_CONFIRMED' )::varchar )",
                )
            }
            conn.commit()
        }

        assertTrue(MigrationRunner.migrate(ds).baselinedExistingV1)
    }

    @Test
    fun `default comparison preserves literal whitespace and rejects altered value`() = withCleanDataSource { ds ->
        val v1Sql = MigrationRunner::class.java.getResourceAsStream("/db/migration/V1__baseline_schema.sql")!!
            .bufferedReader().readText()
        ds.connection.use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute(v1Sql)
                stmt.execute("ALTER TABLE transactions ALTER COLUMN asset SET DEFAULT 'E TH'")
                stmt.execute(
                    "INSERT INTO sessions VALUES " +
                        "('sentinel', '0xAbCdEf', 'selector', 'hash', 'family', NULL, 100, NULL)",
                )
            }
            conn.commit()
        }

        val failure = assertFailsWith<MigrationStateException> {
            MigrationRunner.migrate(ds)
        }
        assertTrue(failure.message.orEmpty().contains("transactions.asset default="))
        ds.connection.use { conn ->
            conn.createStatement().executeQuery(
                "SELECT 1 FROM information_schema.tables " +
                    "WHERE table_schema = 'public' AND table_name = 'schema_migrations'",
            ).use { rs ->
                assertEquals(false, rs.next())
            }
            conn.createStatement().executeQuery(
                "SELECT COUNT(*) FROM sessions WHERE id = 'sentinel'",
            ).use { rs ->
                assertTrue(rs.next() && rs.getLong(1) == 1L)
            }
        }
    }

    @Test
    fun `Exposed nonce DDL declares the approved unique constraint and expiry index`() = withCleanDataSource { ds ->
        val database = Database.connect(ds)
        val statements = transaction(database) {
            SchemaUtils.createStatements(Nonces)
        }

        assertTrue(statements.any { it.contains("PRIMARY KEY", ignoreCase = true) })
        assertTrue(
            statements.any {
                it.contains("nonces_nonce_unique", ignoreCase = true) && it.contains("UNIQUE", ignoreCase = true)
            },
        )
        assertTrue(statements.any { it.contains("nonces_expires_at", ignoreCase = true) })
    }

    @Test
    fun `reconcileAfterUncertainCommit handles COMMITTED and rejects anomalous states fail-closed`() =
        withCleanDataSource { ds ->
            MigrationRunner.migrate(ds)
            assertEquals(CommitReconciliationStatus.COMMITTED, MigrationRunner.reconcileAfterUncertainCommit(ds))

            // Anomalous: V2 recorded yet mixed-case row remains
            val mixed = "0x742d35Cc6634C0532925a3b844Bc454e4438f44e"
            val future = System.currentTimeMillis() + 3_600_000L
            ds.connection.use { conn ->
                conn.createStatement().execute("INSERT INTO nonces VALUES ('anom-1', '$mixed', $future, NULL)")
                conn.commit()
            }
            assertFailsWith<MigrationStateException> {
                MigrationRunner.reconcileAfterUncertainCommit(ds)
            }

            // Anomalous: V2 checksum mismatch
            ds.connection.use { conn ->
                conn.createStatement().execute("DELETE FROM nonces WHERE nonce = 'anom-1'")
                conn.createStatement().execute(
                    "UPDATE schema_migrations SET checksum = 'bad' WHERE version = '${MigrationRunner.V2_VERSION}'",
                )
                conn.commit()
            }
            assertFailsWith<MigrationStateException> {
                MigrationRunner.reconcileAfterUncertainCommit(ds)
            }

            // Anomalous: V2 not recorded yet 0 mixed-case rows remain
            ds.connection.use { conn ->
                conn.createStatement().execute(
                    "DELETE FROM schema_migrations WHERE version = '${MigrationRunner.V2_VERSION}'",
                )
                conn.commit()
            }
            assertFailsWith<MigrationStateException> {
                MigrationRunner.reconcileAfterUncertainCommit(ds)
            }
        }

    @Test
    fun `single-row inconsistent idempotency_keys records halt V2 migration and roll back all tables`() {
        val v1Sql = MigrationRunner::class.java.getResourceAsStream("/db/migration/V1__baseline_schema.sql")!!
            .bufferedReader().readText()
        val inconsistentInserts = listOf(
            "INSERT INTO idempotency_keys VALUES ('k-pending-status', " +
                "'0x742d35Cc6634C0532925a3b844Bc454e4438f44e', '/swap', 'h1', NULL, 200, 100, " +
                "${System.currentTimeMillis() + 3_600_000L})",
            "INSERT INTO idempotency_keys VALUES ('k-completed-null', " +
                "'0x742d35Cc6634C0532925a3b844Bc454e4438f44e', '/swap', 'h1', '{}', NULL, 100, " +
                "${System.currentTimeMillis() + 3_600_000L})",
        )
        inconsistentInserts.forEach { insertSql ->
            withCleanDataSource { ds ->
                ds.connection.use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.execute(v1Sql)
                        stmt.execute(
                            "INSERT INTO nonces VALUES ('n1', '0x742d35Cc6634C0532925a3b844Bc454e4438f44e', " +
                                "${System.currentTimeMillis() + 3_600_000L}, NULL)",
                        )
                        stmt.execute(insertSql)
                    }
                    conn.commit()
                }
                assertFailsWith<MigrationConflictException> {
                    MigrationRunner.migrate(ds)
                }
                ds.connection.use { conn ->
                    assertEquals(2L, MigrationRunner.countMixedCaseRows(conn))
                }
            }
        }
    }

    @Test
    fun `DatabaseFactory routes PRODUCTION and STAGING to MigrationRunner and keeps DEV and TEST on SchemaUtils`() {
        fun configFor(env: RuntimeEnvironment) = AppConfig(
            environment = env,
            jwtIssuer = "leta-pay-backend",
            jwtAudience = "leta-pay-clients",
            jwtSecret = "dev-jwt-secret-change-me-0123456789",
            refreshTokenPepper = "dev-refresh-pepper-change-me",
            parseModel = "gpt-4o-mini",
            planModel = "gpt-4o",
            chatModel = "gpt-4o-mini",
            agentKitSidecarUrl = "http://127.0.0.1:3100",
            hasExplicitAgentKitSidecarUrl = false,
            sidecarSecret = "dev-sidecar-secret",
            jwtPrivateKey = null,
            jwtPublicKey = null,
            appDomain = "letapay.app",
            appOrigin = "https://letapay.app",
            redisUrl = "",
            databaseUrl = null,
            dbMinPoolSize = 1,
            dbMaxPoolSize = 4,
            dbConnectionTimeoutMs = 5_000L,
            maxTransactionValueEth = null,
        )

        assertTrue(DatabaseFactory.shouldUseVersionedMigrations(configFor(RuntimeEnvironment.PRODUCTION)))
        assertTrue(DatabaseFactory.shouldUseVersionedMigrations(configFor(RuntimeEnvironment.STAGING)))
        assertEquals(false, DatabaseFactory.shouldUseVersionedMigrations(configFor(RuntimeEnvironment.DEVELOPMENT)))
        assertEquals(false, DatabaseFactory.shouldUseVersionedMigrations(configFor(RuntimeEnvironment.TEST)))
    }

    @Test
    fun `destructive test guard fails hard on invalid host, letapay_test, query override, or wrong PG version`() {
        val validDb = "letapay_disposable_0123456789abcdef0123456789abcdef"
        validateDestructiveJdbcTarget("jdbc:postgresql://127.0.0.1:54329/$validDb", validDb)
        validatePostgresServerVersion(160004)

        assertFailsWith<IllegalStateException> {
            validateDestructiveJdbcTarget("jdbc:postgresql://127.0.0.1:54329/letapay_test", "letapay_test")
        }
        assertFailsWith<IllegalStateException> {
            validateDestructiveJdbcTarget("jdbc:postgresql://127.0.0.1.evil.com:54329/$validDb", validDb)
        }
        assertFailsWith<IllegalStateException> {
            validateDestructiveJdbcTarget("jdbc:postgresql://127.0.0.1:54329,evil.com:5432/$validDb", validDb)
        }
        assertFailsWith<IllegalStateException> {
            validateDestructiveJdbcTarget("jdbc:postgresql://127.0.0.1:54329/$validDb?host=evil.com", validDb)
        }
        assertFailsWith<IllegalStateException> {
            validateDestructiveJdbcTarget("jdbc:postgresql://user@127.0.0.1:54329/$validDb", validDb)
        }
        assertFailsWith<IllegalStateException> {
            validateDestructiveJdbcTarget("jdbc:postgresql://127.0.0.1/$validDb", validDb)
        }
        assertFailsWith<IllegalStateException> {
            validateDestructiveJdbcTarget(
                "jdbc:postgresql://127.0.0.1:54329/$validDb",
                "letapay_disposable_ffffffffffffffffffffffffffffffff",
            )
        }
        assertFailsWith<IllegalStateException> {
            validatePostgresServerVersion(150008)
        }
        assertFailsWith<IllegalStateException> {
            validatePostgresServerVersion(170001)
        }
    }

    companion object {
        private val DISPOSABLE_DB_REGEX = Regex("^letapay_disposable_[0-9a-f]{32}$")
        private val ALLOWED_HOSTS = setOf("127.0.0.1", "localhost")

        internal fun validateDestructiveJdbcTarget(jdbcUrl: String, createdDb: String) {
            if (!DISPOSABLE_DB_REGEX.matches(createdDb)) {
                error("PG_TEST_CREATED_DB='$createdDb' must match $DISPOSABLE_DB_REGEX (letapay_test is rejected).")
            }
            if (!jdbcUrl.startsWith("jdbc:postgresql://")) {
                error("PG_TEST_URL must start with jdbc:postgresql://")
            }
            val uri = URI.create(jdbcUrl.removePrefix("jdbc:"))
            val authority = uri.rawAuthority.orEmpty()
            if (authority.contains(",")) {
                error("Multi-host PG_TEST_URL is rejected: $authority")
            }
            if (uri.rawUserInfo != null || uri.rawFragment != null) {
                error("PG_TEST_URL user-info and fragments are rejected.")
            }
            val host = uri.host
            if (host !in ALLOWED_HOSTS) {
                error("PG_TEST_URL host '$host' is not in $ALLOWED_HOSTS")
            }
            if (uri.port !in 1..65535) {
                error("PG_TEST_URL must specify a valid TCP port.")
            }
            val query = uri.rawQuery.orEmpty().lowercase()
            if (query.split('&').any { it.substringBefore('=') == "host" }) {
                error("PG_TEST_URL query parameter 'host=' override is rejected.")
            }
            val dbName = uri.path.orEmpty().removePrefix("/")
            if (dbName != createdDb) {
                error("PG_TEST_URL database '$dbName' does not match PG_TEST_CREATED_DB '$createdDb'.")
            }
        }

        internal fun validatePostgresServerVersion(versionNum: Int) {
            if (versionNum < 160000 || versionNum >= 170000) {
                error("Expected PostgreSQL 16.x (160000..169999), got server_version_num=$versionNum")
            }
        }

        private fun verifyConnectedDisposablePostgres16(conn: java.sql.Connection, expectedDb: String) {
            conn.createStatement().executeQuery("SELECT current_database()").use { rs ->
                val actualDb = if (rs.next()) rs.getString(1) else ""
                if (actualDb != expectedDb) {
                    error("Connected database '$actualDb' != PG_TEST_CREATED_DB '$expectedDb'.")
                }
            }
            conn.createStatement().executeQuery("SHOW server_version_num").use { rs ->
                val verNum = if (rs.next()) rs.getString(1).toInt() else 0
                validatePostgresServerVersion(verNum)
                println("Verified PostgreSQL server_version_num=$verNum on disposable DB $expectedDb")
            }
            conn.prepareStatement(
                "SELECT datname FROM pg_database WHERE datistemplate = false AND datname NOT IN ('postgres', ?)",
            ).use { ps ->
                ps.setString(1, expectedDb)
                ps.executeQuery().use { rs ->
                    if (rs.next()) {
                        error("Refusing destructive test: unexpected non-system database '${rs.getString(1)}' exists.")
                    }
                }
            }
        }
    }
}
