package com.jiraagentic.app.security;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;

import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Space access over real HTTP: a signed-in user only reaches the spaces they belong to, and only the
 * owner changes space settings. Before this, every {@code /api/**} endpoint except the issue list
 * accepted any signed-in user for any space.
 *
 * <p>Uses a throwaway {@code authzit_test} database on the local {@code orchestra-postgres}, the same
 * way {@code SearchServiceIT} does. Calls go in with the internal token plus X-User-Id, which the app
 * treats exactly like a user JWT for that user.
 */
@SpringBootTest(properties = {
        "spring.kafka.listener.auto-startup=false",
        "app.security.internal-service-token=test-internal-token",
        "app.opensearch.index.issues=authzit-test-issues",
        "app.opensearch.index.comments=authzit-test-comments",
})
@AutoConfigureMockMvc
class SpaceAuthorizationIT {

    private static final String ADMIN_URL =
            System.getenv().getOrDefault("SEARCH_IT_JDBC_ADMIN", "jdbc:postgresql://localhost:5432/postgres");
    private static final String DB_USER = System.getenv().getOrDefault("SEARCH_IT_DB_USER", "poc");
    private static final String DB_PASSWORD = System.getenv().getOrDefault("SEARCH_IT_DB_PASSWORD", "poc123");
    private static final String TEST_DB = "authzit_test";

    private static final long ALICE = 1L;   // owns both spaces
    private static final long BOB = 2L;     // member of ATLAS only
    private static final long ATLAS = 10L;
    private static final long OTHER = 11L;
    private static final long ATLAS_ISSUE = 100L;
    private static final long OTHER_ISSUE = 200L;
    private static final long ALICE_COMMENT = 7000L;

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

    @BeforeEach
    void seed() {
        jdbc.update("DELETE FROM issue_history");
        jdbc.update("DELETE FROM issue_links");
        jdbc.update("DELETE FROM comments");
        jdbc.update("DELETE FROM issues");
        jdbc.update("DELETE FROM space_members");
        jdbc.update("DELETE FROM spaces");
        jdbc.update("DELETE FROM users");

        Timestamp now = Timestamp.from(Instant.now());
        jdbc.update("INSERT INTO users(id, username, name, email, created_at, updated_at) VALUES (?,?,?,?,?,?)",
                ALICE, "alice", "Alice", "alice@example.com", now, now);
        jdbc.update("INSERT INTO users(id, username, name, email, created_at, updated_at) VALUES (?,?,?,?,?,?)",
                BOB, "bob", "Bob", "bob@example.com", now, now);
        jdbc.update("INSERT INTO spaces(id, name, space_key, issue_counter, owner_id, created_at, updated_at) VALUES (?,?,?,?,?,?,?)",
                ATLAS, "AtlasCart", "ATC", 1, ALICE, now, now);
        jdbc.update("INSERT INTO spaces(id, name, space_key, issue_counter, owner_id, created_at, updated_at) VALUES (?,?,?,?,?,?,?)",
                OTHER, "Other", "OTH", 1, ALICE, now, now);
        member(ATLAS, ALICE, "ADMIN");
        member(ATLAS, BOB, "MEMBER");
        member(OTHER, ALICE, "ADMIN");
        jdbc.update("INSERT INTO issues(id, issue_key, space_id, title, issue_type, status, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?)",
                ATLAS_ISSUE, "ATC-1", ATLAS, "Checkout", "story", "planned", now, now);
        jdbc.update("INSERT INTO issues(id, issue_key, space_id, title, issue_type, status, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?)",
                OTHER_ISSUE, "OTH-1", OTHER, "Secret", "story", "planned", now, now);
        jdbc.update("INSERT INTO comments(id, issue_id, author_id, content, created_at, updated_at) VALUES (?,?,?,?,?,?)",
                ALICE_COMMENT, ATLAS_ISSUE, ALICE, "<p>hi</p>", now, now);
    }

    @Test
    void spaceList_isAlwaysTheCallersOwn_evenIfAnotherUserIdIsSent() throws Exception {
        mvc.perform(as(BOB, get("/api/spaces?userId=" + ALICE)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(ATLAS));
    }

    @Test
    void nonMember_cannotReadAnotherSpace() throws Exception {
        mvc.perform(as(BOB, get("/api/spaces/" + ATLAS + "/issues"))).andExpect(status().isOk());
        mvc.perform(as(BOB, get("/api/spaces/" + OTHER + "/issues"))).andExpect(status().isForbidden());
        mvc.perform(as(BOB, get("/api/spaces/" + OTHER + "/issues/OTH-1"))).andExpect(status().isForbidden());
        mvc.perform(as(BOB, get("/api/spaces/" + OTHER))).andExpect(status().isForbidden());
        mvc.perform(as(BOB, get("/api/spaces/" + OTHER + "/sprints"))).andExpect(status().isForbidden());
    }

    @Test
    void nonMember_cannotReachAnotherSpacesIssueById() throws Exception {
        mvc.perform(as(BOB, get("/api/issues/" + OTHER_ISSUE + "/comments"))).andExpect(status().isForbidden());
        mvc.perform(as(BOB, get("/api/issues/" + OTHER_ISSUE + "/attachments"))).andExpect(status().isForbidden());
        mvc.perform(as(BOB, get("/api/issues/" + OTHER_ISSUE + "/history"))).andExpect(status().isForbidden());
    }

    @Test
    void nonMember_cannotWriteToAnotherSpace() throws Exception {
        mvc.perform(as(BOB, post("/api/spaces/" + OTHER + "/issues")
                        .contentType("application/json").content("{\"title\":\"x\",\"issueType\":\"task\"}")))
                .andExpect(status().isForbidden());
        mvc.perform(as(BOB, post("/api/spaces/" + OTHER + "/members")
                        .contentType("application/json").content("{\"userId\":" + BOB + "}")))
                .andExpect(status().isForbidden());
    }

    @Test
    void member_cannotChangeSpaceSettings_butTheOwnerCan() throws Exception {
        String rename = "{\"name\":\"Renamed\"}";
        mvc.perform(as(BOB, put("/api/spaces/" + ATLAS).contentType("application/json").content(rename)))
                .andExpect(status().isForbidden());
        mvc.perform(as(ALICE, put("/api/spaces/" + ATLAS).contentType("application/json").content(rename)))
                .andExpect(status().isOk());
    }

    @Test
    void commentAuthor_isTheCaller_notTheAuthorIdInTheBody() throws Exception {
        mvc.perform(as(BOB, post("/api/issues/" + ATLAS_ISSUE + "/comments")
                        .contentType("application/json").content("{\"authorId\":" + ALICE + ",\"content\":\"<p>x</p>\"}")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authorId").value(BOB));
    }

    @Test
    void member_cannotEditSomeoneElsesComment() throws Exception {
        mvc.perform(as(BOB, put("/api/issues/" + ATLAS_ISSUE + "/comments/" + ALICE_COMMENT)
                        .contentType("application/json").content("{\"content\":\"<p>changed</p>\"}")))
                .andExpect(status().isForbidden());
    }

    @Test
    void issueLink_cannotPointIntoASpaceTheCallerCannotSee() throws Exception {
        mvc.perform(as(BOB, post("/api/issues/" + ATLAS_ISSUE + "/links")
                        .contentType("application/json").content("{\"relation\":\"blocks\",\"targetIssueKey\":\"OTH-1\"}")))
                .andExpect(status().isForbidden());
    }

    private MockHttpServletRequestBuilder as(long userId, MockHttpServletRequestBuilder request) {
        return request
                .header("X-Internal-Token", "test-internal-token")
                .header("X-User-Id", String.valueOf(userId))
                .header("X-Username", userId == ALICE ? "alice" : "bob");
    }

    private void member(long spaceId, long userId, String role) {
        jdbc.update("INSERT INTO space_members(space_id, user_id, role, joined_at) VALUES (?,?,?,?)",
                spaceId, userId, role, Timestamp.from(Instant.now()));
    }
}
