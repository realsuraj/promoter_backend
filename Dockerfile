FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /src
COPY pom.xml .
COPY .mvn/ci-settings.xml .mvn/ci-settings.xml
COPY src ./src
RUN --mount=type=cache,target=/root/.m2 mvn -s .mvn/ci-settings.xml -B -ntp package -DskipTests

FROM debian:trixie-slim
WORKDIR /app
ENV PROMOTER_IMAGES_DIR=/var/lib/kiosk/images
ENV JWT_SECRET_FILE=/var/lib/kiosk/state/jwt-secret
ENV KIOSK_WEB_BACKUP_DIR=/var/lib/kiosk/state/web-backup
COPY --from=build /src/target/kiosk-backend-1.0.0.jar /app/kiosk-backend.jar
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl openjdk-21-jre-headless postgresql-client-17 \
    && rm -rf /var/lib/apt/lists/* \
    && mkdir -p /var/lib/kiosk/images /var/lib/kiosk/state \
    && chown 10001:10001 /var/lib/kiosk/images /var/lib/kiosk/state
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-Djava.awt.headless=true", "-jar", "/app/kiosk-backend.jar"]
