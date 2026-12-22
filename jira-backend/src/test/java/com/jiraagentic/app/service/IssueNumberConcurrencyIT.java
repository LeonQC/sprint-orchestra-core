package com.jiraagentic.app.service;

import com.jiraagentic.app.entity.Space;
import com.jiraagentic.app.repository.SpaceRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Issue numbers under concurrent creates in one space. Before the fix each create read the counter from
 * the Space entity and wrote back +1, so two requests at once got the same number and one failed with
 * 409 (a k6 run with 50 users in one space: 84% of creates failed).
 *
 * <p>Also covers a pool deadlock the same k6 run found: with the search-index update on the request
 * thread, every pooled connection ended up held by a request waiting for a second one (see
 * {@code SearchIndexAsyncConfig}). The small pool below makes that show up with 8 threads.
 *
 * <p>Goes through MockMvc on purpose: the controller's access check loads the Space before the
 * transaction starts, and that cached copy is what made even SELECT ... FOR UPDATE return an old counter.
 * Uses a throwaway {@code issuenumit_test} database on the local {@code orchestra-postgres}, like
 * {@code SpaceAuthorizationIT}.
 */
@SpringBootTest(properties = {
        "spring.kafka.listener.auto-startup=false",
        "app.security.internal-service-token=test-internal-token",
        "app.opensearch.index.issues=issuenumit-test-issues",
        "app.opensearch.index.comments=issuenumit-test-comments",
        // Fewer connections than concurrent requests: search indexing used to take a second
        // connection while the request still held its first, and this pool size deadlocked it.
        "spring.datasource.hikari.maximum-pool-size=4",
        "spring.datasource.hikari.connection-timeout=5000",
})
@AutoConfigureMockMvc
class IssueNumberConcurrencyIT {

    private static final String ADMIN_URL =
            System.getenv().getOrDefault("SEARCH_IT_JDBC_ADMIN", "jdbc:postgresql://localhost:5432/postgres");
    private static final String DB_USER = System.getenv().getOrDefault("SEARCH_IT_DB_USER", "poc");
    private static final String DB_PASSWORD = System.getenv().getOrDefault("SEARCH_IT_DB_PASSWORD", "poc123");
    private static final String TEST_DB = "issuenumit_test";

    private static final long ALICE = 1L;
    private static final long SPACE = 10L;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> ADMIN_URL.replaceFirst("/[^/]+$", "/" + TEST_DB));
        registry.add("spring.datasource.username", () -> DB_USER);
        registry.add("spring.datasource.password", () -> DB_PASSWORD);
    }

    @BeforeAll
    static void createDatabase() throws Exception {
        runAdmin("DROP DATABASE IF EXISTS " + TEST_DB + " WITH (FORCE)");
        runAdmin("CREATE DATABASE " + TEST_DB);
    }

    @AfterAll
    static void dropDatabase() throws Exception {
        runAdmin("DROP DATABASE IF EXISTS " + TEST_DB + " WITH (FORCE)");
    }

    private static void runAdmin(String sql) throws Exception {
        try (Connection c = DriverManager.getConnection(ADMIN_URL, DB_USER, DB_PASSWORD);
             Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    SpaceRepository spaceRepository;
    @Autowired
    TransactionTemplate tx;

    @BeforeEach
    void seed() {
        jdbc.update("DELETE FROM issue_history");
        jdbc.update("DELETE FROM issues");
        jdbc.update("DELETE FROM space_members");
        jdbc.update("DELETE FROM spaces");
        jdbc.update("DELETE FROM users");

        Timestamp now = Timestamp.from(Instant.now());
        jdbc.update("INSERT INTO users(id, username, name, email, created_at, updated_at) VALUES (?,?,?,?,?,?)",
                ALICE, "alice", "Alice", "alice@example.com", now, now);
        jdbc.update("INSERT INTO spaces(id, name, space_key, issue_counter, owner_id, created_at, updated_at) VALUES (?,?,?,?,?,?,?)",
                SPACE, "AtlasCart", "ATC", 0, ALICE, now, now);
        jdbc.update("INSERT INTO space_members(space_id, user_id, role, joined_at) VALUES (?,?,?,?)",
                SPACE, ALICE, "ADMIN", now);
    }

    @Test
    void concurrentCreatesInOneSpace_allSucceedWithDistinctNumbers() throws Exception {
        int threads = 8;
        int perThread = 5;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Callable<Integer>> calls = new ArrayList<>();
        for (int i = 0; i < threads * perThread; i++) {
            calls.add(this::createIssue);
        }
        List<Integer> statuses = new ArrayList<>();
        for (Future<Integer> f : pool.invokeAll(calls)) {
            statuses.add(f.get());
        }
        pool.shutdown();

        int total = threads * perThread;
        assertThat(statuses).containsOnly(200);
        List<String> keys = jdbc.queryForList("SELECT issue_key FROM issues WHERE space_id = ?", String.class, SPACE);
        Set<String> expected = new HashSet<>();
        for (int n = 1; n <= total; n++) {
            expected.add("ATC-" + n);
        }
        assertThat(new HashSet<>(keys)).isEqualTo(expected);
        assertThat(counter()).isEqualTo(total);
    }

    @Test
    void savingASpaceLoadedEarlier_doesNotWriteAnOldCounterBack() {
        tx.executeWithoutResult(status -> {
            Space space = spaceRepository.findById(SPACE).orElseThrow();   // counter 0 in memory
            jdbc.update("UPDATE spaces SET issue_counter = 5 WHERE id = ?", SPACE);  // others created 5 issues
            space.setName("Renamed");                                       // e.g. a settings edit
        });

        assertThat(counter()).isEqualTo(5);
        assertThat(jdbc.queryForObject("SELECT name FROM spaces WHERE id = ?", String.class, SPACE))
                .isEqualTo("Renamed");
    }

    private int createIssue() throws Exception {
        return mvc.perform(post("/api/spaces/" + SPACE + "/issues")
                        .header("X-Internal-Token", "test-internal-token")
                        .header("X-User-Id", String.valueOf(ALICE))
                        .header("X-Username", "alice")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"load\",\"issueType\":\"task\"}"))
                .andReturn().getResponse().getStatus();
    }

    private int counter() {
        return jdbc.queryForObject("SELECT issue_counter FROM spaces WHERE id = ?", Integer.class, SPACE);
    }
}
