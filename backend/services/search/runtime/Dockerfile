FROM eclipse-temurin:21-jdk AS build
WORKDIR /workspace
COPY backend backend
RUN ./backend/gradlew --no-daemon -p backend :search-runtime:bootJar

FROM eclipse-temurin:21-jre
WORKDIR /opt/bidflow
RUN groupadd --system bidflow && useradd --system --gid bidflow --home-dir /opt/bidflow bidflow
COPY --from=build /workspace/backend/services/search/runtime/build/libs/search-runtime-*.jar app.jar
USER bidflow
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/opt/bidflow/app.jar"]
