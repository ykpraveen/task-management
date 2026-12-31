# Privileged one-shot database bootstrap: psql for cluster objects plus Flyway for
# identity and Supabase policy migrations. Never used by application containers.
FROM flyway/flyway:13.15.0-alpine@sha256:56ecd1448d433845255ef64c7f467bc549c6ede036dcdd25761e8b1f6598662d
USER root
# Base digest stays pinned; apk upgrade applies Alpine security fixes released since then.
# Only the PostgreSQL driver is used: drop the bundled SQL Server and GCP drivers.
RUN apk upgrade --no-cache \
 && apk add --no-cache postgresql17-client \
 && rm -rf /flyway/drivers/mssql-jdbc-*.jar /flyway/drivers/gcp
WORKDIR /bootstrap
COPY infra/database/bootstrap/ /bootstrap/
COPY infra/identity/migrations/ /migrations/identity/
COPY infra/supabase/migrations/ /migrations/supabase/
RUN adduser -D -H -u 10001 bootstrap
USER 10001
ENTRYPOINT ["/bin/sh", "/bootstrap/run.sh"]
