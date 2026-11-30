# Images pinned by ADR-001.
FROM eclipse-temurin:21.0.13_9-jdk AS build
WORKDIR /src
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -q dependency:go-offline
COPY src src
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -q package -DskipTests \
    && cp target/bi-backend-*.jar /app.jar

FROM eclipse-temurin:21.0.13_9-jre
RUN groupadd --system bi && useradd --system --gid bi bi
COPY --from=build /app.jar /app/app.jar
USER bi
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
