package com.example.notifications.delivery;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** Addresses from the read-only {@code identity.directory} contract: active users with an email only. */
public class JdbcRecipientDirectory implements RecipientDirectory {

    private final JdbcTemplate jdbc;

    public JdbcRecipientDirectory(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<String> activeAddress(UUID userId) {
        List<String> rows = jdbc.queryForList(
                "select email from identity.directory where user_id = ? and active and email is not null and email <> ''",
                String.class, userId);
        return rows.stream().findFirst();
    }
}
