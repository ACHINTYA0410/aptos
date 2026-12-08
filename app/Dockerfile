# Build stage: full JDK + Maven. Dependencies are resolved in their own layer so
# code-only changes don't re-download them.
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -q -B dependency:go-offline
COPY src ./src
RUN mvn -q -B package -DskipTests

# Runtime stage: JRE only.
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/target/inventory-*.jar app.jar
EXPOSE 8080
# Exec form: java is PID 1 and receives signals directly.
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
