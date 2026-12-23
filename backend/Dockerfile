# Images pinned by ADR-001.
FROM eclipse-temurin:21.0.13_9-jdk AS build
WORKDIR /src
COPY .mvn .mvn
COPY mvnw pom.xml ./
# Retry the Maven download on HTTP errors and log the status (#413).
ENV WGETRC=/src/.mvn/wgetrc MVNW_VERBOSE=true
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -q dependency:go-offline
COPY src src
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -q package -DskipTests \
    && cp target/bi-backend-*.jar /app.jar

FROM eclipse-temurin:21.0.13_9-jre
# JVM default time zone is fixed to UTC (架构 §2.8.2); a deployment-level TZ must not change query results.
ENV TZ=UTC \
    JAVA_TOOL_OPTIONS="-Duser.timezone=UTC"
RUN groupadd --system bi && useradd --system --gid bi bi
COPY --from=build /app.jar /app/app.jar
USER bi
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
