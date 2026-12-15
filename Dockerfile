FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -B dependency:go-offline
COPY src ./src
RUN mvn -B package -DskipTests

FROM eclipse-temurin:17-jre
WORKDIR /app
ENV PROMOTER_IMAGES_DIR=/var/lib/kiosk/images
ENV JWT_SECRET_FILE=/var/lib/kiosk/state/jwt-secret
COPY --from=build /src/target/kiosk-backend-1.0.0.jar /app/kiosk-backend.jar
RUN mkdir -p /var/lib/kiosk/images /var/lib/kiosk/state \
    && chown 10001:10001 /var/lib/kiosk/images /var/lib/kiosk/state
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-Djava.awt.headless=true", "-jar", "/app/kiosk-backend.jar"]
