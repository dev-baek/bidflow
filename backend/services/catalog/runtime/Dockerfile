FROM eclipse-temurin:21-jdk AS build
WORKDIR /workspace

COPY backend backend
RUN ./backend/gradlew --no-daemon -p backend :catalog-runtime:bootJar

FROM eclipse-temurin:21-jre
WORKDIR /opt/bidflow

RUN groupadd --system bidflow && useradd --system --gid bidflow --home-dir /opt/bidflow bidflow
COPY --from=build /workspace/backend/services/catalog/runtime/build/libs/catalog-runtime-*.jar app.jar

USER bidflow
EXPOSE 8082
ENTRYPOINT ["java", "-jar", "/opt/bidflow/app.jar"]
