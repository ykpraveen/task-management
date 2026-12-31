# Multi-arch (linux/amd64, linux/arm64) build for every Java module in the Maven reactor.
#   docker build -f infra/containers/java-service.Dockerfile --build-arg MODULE=services/task-api .
ARG MODULE

FROM eclipse-temurin:25-jdk@sha256:a3004be8af9de358fb952d3535a3c3475d16d32430b9dff29f91a6fb8f9c8677 AS build
ARG MODULE
WORKDIR /src
COPY mvnw pom.xml ./
COPY .mvn .mvn
COPY services/gateway/pom.xml services/gateway/pom.xml
COPY services/task-api/pom.xml services/task-api/pom.xml
COPY services/notifications/pom.xml services/notifications/pom.xml
COPY tools/identity/pom.xml tools/identity/pom.xml
COPY services services
COPY tools tools
RUN test -n "$MODULE" \
 && ./mvnw -B -q -pl "$MODULE" -am -DskipTests -Dmaven.test.skip=true package \
 && cp "$MODULE/target/app.jar" /app.jar

FROM eclipse-temurin:25-jre-alpine@sha256:69c2a26e9894016e274c880fa542956d005b3755f84db765145185e87405bd89
# Base digest stays pinned; apk upgrade applies Alpine security fixes released since then.
RUN apk upgrade --no-cache \
 && addgroup -S -g 10001 app && adduser -S -D -H -u 10001 -G app app
WORKDIR /app
COPY --from=build /app.jar /app/app.jar
COPY infra/containers/java-entrypoint.sh /app/entrypoint.sh
USER 10001:10001
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=60 -XX:+ExitOnOutOfMemoryError"
ENTRYPOINT ["/bin/sh", "/app/entrypoint.sh"]
CMD ["serve"]
