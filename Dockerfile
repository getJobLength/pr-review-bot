# syntax=docker/dockerfile:1

# ---- build ---------------------------------------------------------------
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
RUN chmod +x mvnw && ./mvnw -B -q dependency:go-offline
COPY src/ src/
COPY application-example.yml ./
RUN ./mvnw -B -q package -DskipTests \
 && java -Djarmode=tools -jar target/bitbucket-review-bot.jar extract --layers --launcher --destination /extracted

# ---- runtime -------------------------------------------------------------
FROM eclipse-temurin:21-jre
RUN groupadd --system reviewbot && useradd --system --gid reviewbot --home /app reviewbot
WORKDIR /app
COPY --from=build /extracted/dependencies/ ./
COPY --from=build /extracted/spring-boot-loader/ ./
COPY --from=build /extracted/snapshot-dependencies/ ./
COPY --from=build /extracted/application/ ./
USER reviewbot
EXPOSE 8080
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
HEALTHCHECK --interval=30s --timeout=5s --start-period=40s --retries=3 \
  CMD ["bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/8080 && printf 'GET /actuator/health HTTP/1.0\r\n\r\n' >&3 && grep -q UP <&3"]
# Server mode by default; CLI: docker run --rm --env-file .env IMAGE review --workspace W --repo R --pr N --dry-run
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
