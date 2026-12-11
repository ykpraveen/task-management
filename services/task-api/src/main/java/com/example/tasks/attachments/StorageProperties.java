package com.example.tasks.attachments;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Private Supabase Storage bucket reached through the internal API gateway. The secret key is a
 * server-only credential and never leaves the task API.
 */
@ConfigurationProperties("storage")
public record StorageProperties(String url, String bucket, String secretKey) {

    @Override
    public String toString() {
        return "StorageProperties[url=" + url + ", bucket=" + bucket + ", secretKey=<redacted>]";
    }
}
