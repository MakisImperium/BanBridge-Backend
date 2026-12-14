# Helmvard: Build mit Maven, Laufzeit nur mit JRE und eigenem, unprivilegiertem Benutzer.
FROM maven:3-eclipse-temurin-25 AS build
WORKDIR /src
COPY backend/pom.xml .
RUN mvn -q -B dependency:go-offline
COPY backend/src ./src
RUN mvn -q -B -DskipTests package

FROM eclipse-temurin:25-jre
RUN groupadd --system --gid 10001 helmvard \
 && useradd --system --uid 10001 --gid helmvard --home-dir /app --shell /usr/sbin/nologin helmvard \
 && mkdir -p /app/data && chown -R helmvard:helmvard /app
WORKDIR /app
COPY --from=build /src/target/helmvard.jar /app/helmvard.jar
USER helmvard
EXPOSE 8080
# Gesund, sobald die API antwortet und die Datenbank erreichbar ist (ohne zusätzliche Pakete wie curl)
HEALTHCHECK --interval=15s --timeout=5s --start-period=60s --retries=4 \
  CMD bash -c 'exec 3<>/dev/tcp/127.0.0.1/8080 && printf "GET /api/server/health HTTP/1.0\r\nHost: localhost\r\n\r\n" >&3 && grep -q "\"dbOk\":true" <&3'
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-XX:+ExitOnOutOfMemoryError", "-jar", "/app/helmvard.jar", "/app/data/helmvard.yml"]
