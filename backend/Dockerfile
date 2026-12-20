# Строи се от корена на репото: docker compose build (context: ., dockerfile: backend/Dockerfile)
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle gradle
COPY backend/build.gradle.kts backend/
RUN chmod +x gradlew && ./gradlew --no-daemon :backend:dependencies > /dev/null
COPY backend/src backend/src
RUN ./gradlew --no-daemon :backend:bootJar -x test

FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 tms && mkdir -p /data/files && chown tms /data/files
COPY --from=build /src/backend/build/libs/tms.jar /app/tms.jar
USER tms
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/tms.jar"]
