# Stage 1: compile, run the unit tests, and build one runnable jar.
# (The integration test is skipped here because it only runs when TEST_DB_URL is set.)
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /build
COPY pom.xml .
COPY src src
RUN mvn -B -q package

# Stage 2: only a Java runtime and the jar. No Maven, no source code.
FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /build/target/email-delivery-system.jar /app/email-delivery-system.jar
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/email-delivery-system.jar"]
