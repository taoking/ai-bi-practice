# Images pinned by ADR-001.
FROM eclipse-temurin:21.0.13_9-jdk AS build
WORKDIR /src
COPY .mvn .mvn
COPY mvnw pom.xml ./
# Retry the Maven download on HTTP errors and log the status (#413).
ENV WGETRC=/src/.mvn/wgetrc MVNW_VERBOSE=true
# CI puts its cached Maven distribution in .mvn/dists (#465) and dependencies in .mvn/repository (#505),
# so the build downloads nothing. Without those directories, both are downloaded as before.
RUN --mount=type=cache,target=/root/.m2 \
    if [ -d .mvn/dists ]; then mkdir -p /root/.m2/wrapper/dists && cp -R .mvn/dists/. /root/.m2/wrapper/dists/; fi \
    && if [ -d .mvn/repository ]; then mkdir -p /root/.m2/repository && cp -R .mvn/repository/. /root/.m2/repository/; \
       else ./mvnw -B -q dependency:go-offline; fi
COPY src src
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -q package -DskipTests \
    && cp target/bi-backend-*.jar /app.jar

FROM eclipse-temurin:21.0.13_9-jre
# JVM default time zone is fixed to UTC (架构 §2.8.2); a deployment-level TZ must not change query results.
# BI_TIME_ZONE (架构 §2.8.6) is a separate setting for reports; it neither reads nor changes TZ.
ENV TZ=UTC \
    JAVA_TOOL_OPTIONS="-Duser.timezone=UTC"
RUN groupadd --system bi && useradd --system --gid bi bi
COPY --from=build /app.jar /app/app.jar
USER bi
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
