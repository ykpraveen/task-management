package com.example.notifications.delivery;

import java.util.Optional;
import java.util.UUID;

/**
 * Email addresses from the identity-owned directory. Empty for an inactive, deleted or unknown
 * user. Throws {@link org.springframework.dao.DataAccessException} when the directory is unavailable.
 */
public interface RecipientDirectory {

    Optional<String> activeAddress(UUID userId);
}
