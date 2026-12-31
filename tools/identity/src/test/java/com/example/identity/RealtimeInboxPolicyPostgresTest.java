package com.example.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * T096/T101: the Realtime private-inbox migration ({@code infra/supabase/migrations/V3}) applied
 * by Flyway after the identity migrations, as {@code db-bootstrap} does, over stand-ins for the
 * Realtime-owned objects it depends on ({@code realtime.messages}, {@code realtime.topic()},
 * {@code _realtime.tenants}). Queries run as the {@code authenticated}/{@code anon} roles with the
 * same settings Realtime uses to authorize a join ({@code request.jwt.claim.sub},
 * {@code realtime.topic}).
 *
 * <p>This proves the SQL authorization only. It does not replace the end-to-end check against the
 * pinned Realtime image (join, receipt and denial through the gateway), which needs the full stack.
 */
@Testcontainers
class RealtimeInboxPolicyPostgresTest {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

    static JdbcTemplate admin;

    /** Column names follow the pinned Realtime image's realtime.messages and _realtime.tenants. */
    static final String REALTIME_STUB = """
            create schema realtime;
            create table realtime.messages (
                id          bigserial,
                topic       text not null,
                extension   text not null,
                event       text,
                payload     jsonb,
                private     boolean default false,
                inserted_at timestamp not null default now(),
                primary key (id, inserted_at)
            );
            create function realtime.topic() returns text language sql stable as $$
                select nullif(current_setting('realtime.topic', true), '')
            $$;
            grant usage on schema realtime to anon, authenticated;
            -- Broad defaults the migration must narrow.
            grant select, insert, update, delete on realtime.messages to anon, authenticated;
            grant execute on function realtime.topic() to anon, authenticated;

            create schema _realtime;
            create table _realtime.tenants (
                id           uuid primary key default gen_random_uuid(),
                external_id  text unique,
                private_only boolean not null default false
            );
            insert into _realtime.tenants (external_id) values ('realtime-dev');
            """;

    UUID ada;
    UUID bob;

    @BeforeAll
    static void migrate() throws Exception {
        admin = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
        admin.execute(Files.readString(Path.of("src/test/resources/auth-stub.sql")));
        admin.execute(REALTIME_STUB);
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("filesystem:../../infra/identity/migrations", "filesystem:../../infra/supabase/migrations")
                .schemas("identity")
                .createSchemas(false)
                .table("bootstrap_schema_history")
                .load()
                .migrate();
        admin.update("insert into identity.settings (default_time_zone) values ('Europe/Berlin')");
    }

    @BeforeEach
    void seed() {
        admin.update("delete from realtime.messages");
        admin.update("delete from auth.users");
        admin.update("delete from identity.directory_user");
        ada = user("ada@demo.invalid");
        bob = user("bob@demo.invalid");
        message("user:" + ada, "broadcast");
        message("user:" + ada, "presence");
        message("user:" + bob, "broadcast");
    }

    UUID user(String email) {
        UUID id = UUID.randomUUID();
        admin.update("insert into auth.users (id, email, email_confirmed_at) values (?, ?, now())", id, email);
        return id;
    }

    void message(String topic, String extension) {
        admin.update("""
                insert into realtime.messages (topic, extension, event, payload, private)
                values (?, ?, 'inbox.changed', '{"signalId":"1","occurredAt":"2026-12-31T10:00:00Z"}', true)
                """, topic, extension);
    }

    /** Rows visible to {@code role} with Realtime's join settings, or the SQL error as an exception. */
    List<Map<String, Object>> visible(String role, UUID subject, String topic) {
        return admin.execute((java.sql.Connection c) -> {
            boolean auto = c.getAutoCommit();
            c.setAutoCommit(false);
            try (var st = c.createStatement()) {
                st.execute("set local role " + role);
                st.execute("select set_config('request.jwt.claim.sub', '" + (subject == null ? "" : subject) + "', true)");
                st.execute("select set_config('realtime.topic', '" + (topic == null ? "" : topic) + "', true)");
                try (var rs = st.executeQuery("select topic, extension from realtime.messages order by id")) {
                    List<Map<String, Object>> rows = new java.util.ArrayList<>();
                    while (rs.next()) {
                        rows.add(Map.of("topic", rs.getString(1), "extension", rs.getString(2)));
                    }
                    return rows;
                }
            } finally {
                c.rollback();
                c.setAutoCommit(auto);
            }
        });
    }

    @Test
    void anActiveUserReceivesOnlyBroadcastOnTheirOwnTopic() {
        assertThat(visible("authenticated", ada, "user:" + ada))
                .containsExactly(Map.of("topic", "user:" + ada, "extension", "broadcast"));
    }

    @Test
    void anotherUsersTopicIsDenied() {
        assertThat(visible("authenticated", ada, "user:" + bob)).isEmpty();
    }

    @Test
    void theRealtimePrefixOrAnyOtherTopicShapeIsDenied() {
        assertThat(visible("authenticated", ada, "realtime:user:" + ada)).isEmpty();
        assertThat(visible("authenticated", ada, "user:" + ada.toString().toUpperCase())).isEmpty();
        assertThat(visible("authenticated", ada, "public")).isEmpty();
        assertThat(visible("authenticated", ada, null)).isEmpty();
    }

    @Test
    void anAuthenticatedSessionWithoutASubjectSeesNothing() {
        assertThat(visible("authenticated", null, "user:" + ada)).isEmpty();
    }

    @Test
    void theAnonRoleHasNoAccessAtAll() {
        assertThatThrownBy(() -> visible("anon", ada, "user:" + ada))
                .isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("permission denied");
    }

    @Test
    void deactivatedAndDeletedAccountsAreDenied() {
        admin.update("update auth.users set banned_until = now() + interval '1 day' where id = ?", ada);
        assertThat(visible("authenticated", ada, "user:" + ada)).isEmpty();

        admin.update("delete from auth.users where id = ?", bob);
        assertThat(visible("authenticated", bob, "user:" + bob)).isEmpty();
    }

    @Test
    void browsersCannotSendOrChangeMessages() {
        for (String sql : List.of(
                "insert into realtime.messages (topic, extension, payload) values ('user:" + ada + "', 'broadcast', '{}')",
                "update realtime.messages set payload = '{}'",
                "delete from realtime.messages")) {
            assertThatThrownBy(() -> admin.execute((java.sql.Connection c) -> {
                c.setAutoCommit(false);
                try (var st = c.createStatement()) {
                    st.execute("set local role authenticated");
                    st.execute("select set_config('request.jwt.claim.sub', '" + ada + "', true)");
                    st.execute("select set_config('realtime.topic', 'user:" + ada + "', true)");
                    st.execute(sql);
                    return null;
                } finally {
                    c.rollback();
                    c.setAutoCommit(true);
                }
            })).as(sql).isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("permission denied");
        }
    }

    @Test
    void theOnlyPolicyIsTheReceiveOnlySelectPolicy() {
        assertThat(admin.queryForList("""
                select policyname, cmd, roles::text as roles from pg_policies
                where schemaname = 'realtime' and tablename = 'messages'
                """)).containsExactly(Map.of("policyname", "inbox_receive_own_topic", "cmd", "SELECT", "roles", "{authenticated}"));
        assertThat(admin.queryForObject(
                "select relrowsecurity from pg_class where oid = 'realtime.messages'::regclass", Boolean.class)).isTrue();
    }

    @Test
    void theTenantStaysPrivateOnlyAcrossReseedsAndUpdates() {
        assertThat(admin.queryForObject("select private_only from _realtime.tenants where external_id = 'realtime-dev'",
                Boolean.class)).isTrue();

        // What the image's seed does on every boot: delete and re-insert with the column default.
        admin.update("delete from _realtime.tenants where external_id = 'realtime-dev'");
        admin.update("insert into _realtime.tenants (external_id) values ('realtime-dev')");
        assertThat(admin.queryForObject("select private_only from _realtime.tenants where external_id = 'realtime-dev'",
                Boolean.class)).isTrue();

        admin.update("update _realtime.tenants set private_only = false");
        assertThat(admin.queryForObject("select private_only from _realtime.tenants where external_id = 'realtime-dev'",
                Boolean.class)).isTrue();
    }
}
